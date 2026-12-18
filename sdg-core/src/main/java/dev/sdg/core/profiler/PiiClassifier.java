package dev.sdg.core.profiler;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.profiler.StatisticalProfile.PiiFinding;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;

import java.math.BigInteger;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Hybrid name-heuristic and content-pattern PII/sensitive-data classifier.
 * <p>
 * Any sample values passed into {@link #classifyColumn(TableDef, ColumnDef, List)} are inspected
 * strictly in memory to compute match ratios and checksum validity (Luhn for PANs, ISO 7064 mod-97
 * for IBANs) and are never retained, logged, or included in the returned {@link PiiFinding}.
 */
public final class PiiClassifier {

    private static final Pattern EMAIL_RE = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern SSN_DASH_RE = Pattern.compile("^(?!000|666|9\\d{2})\\d{3}-(?!00)\\d{2}-(?!0000)\\d{4}$");
    private static final Pattern SSN_ANY_RE = Pattern.compile("^\\d{3}-\\d{2}-\\d{4}$");
    private static final Pattern EIN_RE = Pattern.compile("^\\d{2}-\\d{7}$");
    private static final Pattern PHONE_RE = Pattern.compile("^(?:\\+?\\d{1,3}[\\s.-]?)?\\(?\\d{3}\\)?[\\s.-]\\d{3}[\\s.-]\\d{4}$");
    private static final Pattern IPV4_RE = Pattern.compile("^(?:(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)$");
    private static final Pattern IBAN_RE = Pattern.compile("^[A-Z]{2}\\d{2}[A-Z0-9]{11,30}$");
    private static final Pattern ZIP_RE = Pattern.compile("^\\d{5}(?:-\\d{4})?$");
    private static final Pattern DIGITS_ONLY = Pattern.compile("^\\d+$");

    private static final ProjectConfigLoader CONFIG_LOADER = new ProjectConfigLoader();

    private record Signal(
            MaskStrategy strategy,
            String category,
            String sensitivity,
            double confidence,
            String reason,
            String generatorType,
            String providerOrMask
    ) {}

    public record AutoPiiResult(
            ProjectConfig config,
            int generationRulesAdded,
            int maskingRulesAdded,
            List<String> details
    ) {}

    private PiiClassifier() {}

    /** Classifies all generatable columns in a schema using name/type heuristics only. */
    public static List<PiiFinding> classifySchema(SchemaModel schema) {
        if (schema == null) return List.of();
        List<PiiFinding> findings = new ArrayList<>();
        for (TableDef table : schema.allTables()) {
            for (ColumnDef col : table.generatableColumns()) {
                classifyColumn(table, col, List.of()).ifPresent(findings::add);
            }
        }
        return findings;
    }

    /**
     * Classifies a single column combining metadata heuristics and optional in-memory sample values.
     * Raw sample values never leave this method.
     */
    public static Optional<PiiFinding> classifyColumn(TableDef table, ColumnDef col, List<String> sampleValues) {
        if (table == null || col == null || col.identity() || col.isSystemManaged()) {
            return Optional.empty();
        }
        String tableName = table.id().qualifiedName();
        Signal nameSig = detectByName(col);
        Signal contentSig = detectByContent(col, sampleValues);

        if (nameSig == null && contentSig == null) {
            return Optional.empty();
        }
        if (nameSig != null && contentSig != null) {
            boolean compatible = nameSig.strategy == contentSig.strategy
                    || (nameSig.category.equals(contentSig.category));
            Signal chosen = (contentSig.confidence >= nameSig.confidence || "HIGH".equals(contentSig.sensitivity))
                    ? contentSig : nameSig;
            double conf = compatible
                    ? Math.min(0.99, Math.max(nameSig.confidence, contentSig.confidence) + 0.08)
                    : Math.max(nameSig.confidence, contentSig.confidence);
            String reason = compatible
                    ? nameSig.reason + "; confirmed by " + contentSig.reason
                    : contentSig.reason + " (column name also suggests " + nameSig.category.toLowerCase(Locale.ROOT) + ")";
            return Optional.of(toFinding(tableName, col.name(), chosen, conf, "NAME_AND_CONTENT", reason));
        }
        if (contentSig != null) {
            // Avoid flagging plain 5-digit numeric codes as ZIP unless column name also hints location
            if (contentSig.strategy == MaskStrategy.ZIP) {
                return Optional.empty();
            }
            return Optional.of(toFinding(tableName, col.name(), contentSig, contentSig.confidence, "CONTENT", contentSig.reason));
        }
        return Optional.of(toFinding(tableName, col.name(), nameSig, nameSig.confidence, "NAME", nameSig.reason));
    }

    private static PiiFinding toFinding(
            String table, String column, Signal s, double confidence, String source, String reason
    ) {
        return new PiiFinding(
                table, column, s.strategy, s.category, s.sensitivity,
                confidence, source, reason, s.generatorType, s.providerOrMask
        );
    }

    private static Signal detectByName(ColumnDef col) {
        String norm = col.name().replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
        LogicalType lt = col.logicalType();

        // Check expanded specific patterns first (before broad DataMasker heuristics like contains("pan"))
        if (lt == LogicalType.STRING || lt == LogicalType.CHAR || lt == LogicalType.CLOB) {
            if (norm.contains("password") || norm.contains("passwd") || norm.endsWith("secret")
                    || norm.contains("apikey") || norm.contains("accesstoken") || norm.contains("privatekey")) {
                return new Signal(MaskStrategy.TEXT_REDACT, "CREDENTIAL", "HIGH", 0.92,
                        "Column name matches credential/secret pattern", "STRING", "ALPHANUMERIC");
            }
            if (norm.contains("iban")) {
                return new Signal(MaskStrategy.ACCOUNT_CODE, "FINANCIAL", "HIGH", 0.94,
                        "Column name matches IBAN", "FAKER", "finance.validIban");
            }
            if (norm.contains("routingnum") || norm.equals("routing") || norm.contains("abanum")) {
                return new Signal(MaskStrategy.ACCOUNT_CODE, "FINANCIAL", "MEDIUM", 0.88,
                        "Column name matches bank routing number", "FAKER", "finance.routingNumber");
            }
            if (norm.contains("passport")) {
                return new Signal(MaskStrategy.HASH_PRESERVE_FORMAT, "GOVERNMENT_ID", "HIGH", 0.93,
                        "Column name matches passport identifier", "PATTERN", "AA#######");
            }
            if (norm.contains("driverlic") || norm.contains("driverslic") || norm.equals("dlnumber")) {
                return new Signal(MaskStrategy.HASH_PRESERVE_FORMAT, "GOVERNMENT_ID", "HIGH", 0.90,
                        "Column name matches driver's license", "PATTERN", "DL-########");
            }
            if (norm.equals("ein") || norm.equals("fein") || norm.contains("employerid")) {
                return new Signal(MaskStrategy.SSN, "GOVERNMENT_ID", "HIGH", 0.88,
                        "Column name matches EIN / employer tax ID", "FAKER", "id.testEin");
            }
            if (norm.equals("mrn") || norm.contains("medicalrecord") || norm.contains("patientid")) {
                return new Signal(MaskStrategy.HASH_PRESERVE_FORMAT, "HEALTH", "HIGH", 0.90,
                        "Column name matches medical record / patient identifier", "PATTERN", "MRN-########");
            }
            if (norm.equals("npi") || norm.equals("npinumber")) {
                return new Signal(MaskStrategy.HASH_PRESERVE_FORMAT, "HEALTH", "MEDIUM", 0.88,
                        "Column name matches healthcare NPI", "FAKER", "healthcare.npi");
            }
            if (norm.equals("ip") || norm.contains("ipaddr") || norm.equals("ipv4") || norm.equals("clientip")) {
                return new Signal(MaskStrategy.HASH_PRESERVE_FORMAT, "NETWORK", "MEDIUM", 0.86,
                        "Column name matches IP address", "FAKER", "internet.ipV4Address");
            }
            if (norm.equals("vin") || norm.equals("vehiclenum")) {
                return new Signal(MaskStrategy.HASH_PRESERVE_FORMAT, "IDENTITY", "LOW", 0.82,
                        "Column name matches vehicle VIN", "FAKER", "auto.vin");
            }
            if (norm.equals("username") || norm.equals("loginname") || norm.equals("loginid")) {
                return new Signal(MaskStrategy.HASH_PRESERVE_FORMAT, "IDENTITY", "MEDIUM", 0.78,
                        "Column name matches user login identifier", "FAKER", "internet.emailAddress");
            }
            if (norm.contains("accountnum") || norm.contains("acctnum") || norm.equals("bankaccount")) {
                return new Signal(MaskStrategy.ACCOUNT_CODE, "FINANCIAL", "HIGH", 0.84,
                        "Column name matches bank/account number", "PATTERN", "ACCT-########");
            }
        }

        Optional<MaskStrategy> base = DataMasker.detectPiiStrategy(col);
        if (base.isEmpty()) return null;
        MaskStrategy st = base.get();

        // Guard DataMasker's broad contains("pan") against words like "time_span", "expansion", "panel", "japan"
        String rawLower = col.name().toLowerCase(Locale.ROOT);
        boolean isPanToken = rawLower.equals("pan")
                || rawLower.endsWith("_pan")
                || rawLower.startsWith("pan_")
                || rawLower.contains("_pan_")
                || rawLower.endsWith("-pan")
                || rawLower.startsWith("pan-");
        if (st == MaskStrategy.CREDIT_CARD
                && !norm.contains("card")
                && !isPanToken
                && !norm.contains("primaryaccount")) {
            return null;
        }

        return switch (st) {
            case FIRST_NAME -> new Signal(st, "IDENTITY", "MEDIUM", 0.90,
                    "Column name matches first name", "FAKER", "name.firstName");
            case LAST_NAME -> new Signal(st, "IDENTITY", "MEDIUM", 0.90,
                    "Column name matches last name", "FAKER", "name.lastName");
            case FULL_NAME -> new Signal(st, "IDENTITY", "MEDIUM", 0.88,
                    "Column name matches person/contact name", "FAKER", "name.fullName");
            case EMAIL, EMAIL_PRESERVE_DOMAIN -> new Signal(st, "CONTACT", "MEDIUM", 0.92,
                    "Column name matches email address", "FAKER", "internet.emailAddress");
            case PHONE -> new Signal(st, "CONTACT", "MEDIUM", 0.88,
                    "Column name matches phone/mobile/fax number", "FAKER", "phoneNumber.phoneNumber");
            case SSN -> new Signal(st, "GOVERNMENT_ID", "HIGH", 0.95,
                    "Column name matches SSN / tax ID / national ID", "FAKER", "id.testSsn");
            case CREDIT_CARD -> new Signal(st, "FINANCIAL", "HIGH", 0.94,
                    "Column name matches payment card / PAN", "FAKER", "finance.luhnCard");
            case ADDRESS -> new Signal(st, "CONTACT", "MEDIUM", 0.85,
                    "Column name matches street address", "FAKER", "address.streetAddress");
            case CITY -> new Signal(st, "DEMOGRAPHIC", "LOW", 0.78,
                    "Column name matches city", "FAKER", "address.city");
            case ZIP -> new Signal(st, "DEMOGRAPHIC", "LOW", 0.78,
                    "Column name matches ZIP / postal code", "FAKER", "address.zipCode");
            case COMPANY -> new Signal(st, "IDENTITY", "LOW", 0.75,
                    "Column name matches company / vendor name", "FAKER", "company.name");
            case DATE_SHIFT -> new Signal(st, "DEMOGRAPHIC", "MEDIUM", 0.90,
                    "Column name matches date of birth", "RANGE", null);
            case NUMERIC_NOISE -> new Signal(st, "FINANCIAL", "MEDIUM", 0.84,
                    "Column name matches salary / income", "RANGE", null);
            case TEXT_REDACT -> new Signal(st, "FREE_TEXT", "LOW", 0.70,
                    "Column name matches free-text notes/comments", "FAKER", "lorem.sentence");
            case ACCOUNT_CODE, HASH_PRESERVE_FORMAT, NULLIFY, CONSTANT,
                 FPE_FORMAT, FPE_CREDIT_CARD, FPE_SSN, FPE_IBAN, FPE_INTEGER -> new Signal(st, "IDENTITY", "MEDIUM", 0.75,
                    "Column name matches sensitive identifier", "PATTERN", "ID-########");
        };
    }

    private static Signal detectByContent(ColumnDef col, List<String> samples) {
        if (samples == null || samples.isEmpty()) return null;
        if (col.logicalType() != LogicalType.STRING
                && col.logicalType() != LogicalType.CHAR
                && col.logicalType() != LogicalType.CLOB) {
            return null;
        }
        int total = 0;
        int email = 0, ssn = 0, ein = 0, card = 0, iban = 0, phone = 0, ipv4 = 0, zip = 0;
        for (String raw : samples) {
            if (raw == null) continue;
            String s = raw.trim();
            if (s.isEmpty() || s.length() > 120) continue;
            total++;
            if (EMAIL_RE.matcher(s).matches()) email++;
            if (SSN_DASH_RE.matcher(s).matches() || SSN_ANY_RE.matcher(s).matches()) ssn++;
            if (EIN_RE.matcher(s).matches()) ein++;
            if (isValidLuhnCard(s)) card++;
            if (isValidIban(s)) iban++;
            if (PHONE_RE.matcher(s).matches()) phone++;
            if (IPV4_RE.matcher(s).matches()) ipv4++;
            if (ZIP_RE.matcher(s).matches()) zip++;
        }
        if (total < 3) return null;

        double threshold = 0.60;
        if ((double) ssn / total >= threshold) {
            return new Signal(MaskStrategy.SSN, "GOVERNMENT_ID", "HIGH", pctConf(ssn, total),
                    pctLabel(ssn, total) + " of sampled values match SSN format", "FAKER", "id.testSsn");
        }
        if ((double) card / total >= threshold) {
            return new Signal(MaskStrategy.CREDIT_CARD, "FINANCIAL", "HIGH", pctConf(card, total),
                    pctLabel(card, total) + " of sampled values pass Luhn payment-card check", "FAKER", "finance.luhnCard");
        }
        if ((double) iban / total >= threshold) {
            return new Signal(MaskStrategy.ACCOUNT_CODE, "FINANCIAL", "HIGH", pctConf(iban, total),
                    pctLabel(iban, total) + " of sampled values pass IBAN mod-97 check", "FAKER", "finance.validIban");
        }
        if ((double) email / total >= threshold) {
            return new Signal(MaskStrategy.EMAIL, "CONTACT", "MEDIUM", pctConf(email, total),
                    pctLabel(email, total) + " of sampled values match email format", "FAKER", "internet.emailAddress");
        }
        if ((double) phone / total >= threshold) {
            return new Signal(MaskStrategy.PHONE, "CONTACT", "MEDIUM", pctConf(phone, total),
                    pctLabel(phone, total) + " of sampled values match phone format", "FAKER", "phoneNumber.phoneNumber");
        }
        if ((double) ipv4 / total >= threshold) {
            return new Signal(MaskStrategy.HASH_PRESERVE_FORMAT, "NETWORK", "MEDIUM", pctConf(ipv4, total),
                    pctLabel(ipv4, total) + " of sampled values match IPv4 format", "FAKER", "internet.ipV4Address");
        }
        if ((double) ein / total >= threshold) {
            return new Signal(MaskStrategy.SSN, "GOVERNMENT_ID", "HIGH", pctConf(ein, total) - 0.05,
                    pctLabel(ein, total) + " of sampled values match EIN format", "FAKER", "id.testEin");
        }
        if ((double) zip / total >= 0.80) {
            return new Signal(MaskStrategy.ZIP, "DEMOGRAPHIC", "LOW", 0.65,
                    pctLabel(zip, total) + " of sampled values match ZIP code format", "FAKER", "address.zipCode");
        }
        return null;
    }

    private static double pctConf(int matches, int total) {
        double ratio = (double) matches / total;
        return Math.clamp(0.65 + 0.30 * ratio, 0.65, 0.96);
    }

    private static String pctLabel(int matches, int total) {
        return Math.round((matches * 100.0) / total) + "%";
    }

    /** Validates 13–19 digit payment card number with major network prefix and Luhn checksum. */
    public static boolean isValidLuhnCard(String raw) {
        if (raw == null) return false;
        String digits = raw.replace(" ", "").replace("-", "");
        int len = digits.length();
        if (len < 13 || len > 19 || !DIGITS_ONLY.matcher(digits).matches()) return false;
        char first = digits.charAt(0);
        if (first != '3' && first != '4' && first != '5' && first != '6') return false;
        int sum = 0;
        boolean alt = false;
        for (int i = len - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (alt) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alt = !alt;
        }
        return sum % 10 == 0;
    }

    /** Validates IBAN structure and ISO 7064 mod-97-10 checksum. */
    public static boolean isValidIban(String raw) {
        if (raw == null) return false;
        String cleaned = raw.replace(" ", "").toUpperCase(Locale.ROOT);
        if (!IBAN_RE.matcher(cleaned).matches()) return false;
        String rearranged = cleaned.substring(4) + cleaned.substring(0, 4);
        StringBuilder numeric = new StringBuilder(rearranged.length() * 2);
        for (int i = 0; i < rearranged.length(); i++) {
            char c = rearranged.charAt(i);
            if (c >= '0' && c <= '9') {
                numeric.append(c);
            } else {
                numeric.append(c - 'A' + 10);
            }
        }
        return new BigInteger(numeric.toString()).mod(BigInteger.valueOf(97)).intValue() == 1;
    }

    /**
     * Applies selected {@link PiiFinding}s onto a deep copy of {@code source} without mutating it.
     * Can populate synthetic Faker/Pattern generation rules and/or Copy-and-Mask policies.
     */
    public static AutoPiiResult applyAutoPiiRules(
            ProjectConfig source,
            SchemaModel schema,
            List<PiiFinding> findings,
            boolean applyGenerationRules,
            boolean applyMaskingPolicy,
            boolean overwriteExisting
    ) {
        Objects.requireNonNull(source, "source config must not be null");
        ProjectConfig copy = CONFIG_LOADER.parseYaml(CONFIG_LOADER.toYaml(source));
        if (findings == null || findings.isEmpty()) {
            return new AutoPiiResult(copy, 0, 0, List.of());
        }
        int genAdded = 0;
        int maskAdded = 0;
        List<String> details = new ArrayList<>();

        for (PiiFinding f : findings) {
            if (f == null || f.table() == null || f.column() == null) continue;
            TableDef table = resolveTable(schema, f.table());
            ColumnDef col = table != null ? table.findColumn(f.column()).orElse(null) : null;
            String tableKey = table != null
                    ? findExistingTableKey(copy, table.id().qualifiedName(), table.id().sqlName(), table.id().name())
                    : f.table();
            String colName = col != null ? col.name() : f.column();

            if (applyGenerationRules && f.suggestedGeneratorType() != null && !"RANGE".equals(f.suggestedGeneratorType())) {
                if (col == null || (!col.isAutoGenerated() && !table.isPrimaryKeyColumn(colName))) {
                    TableConfig tc = resolveOrCreateTable(copy, tableKey);
                    String existingKey = findColumnKeyCaseInsensitive(tc.getColumns(), colName);
                    if (existingKey == null || overwriteExisting) {
                        ColumnRuleConfig rule = buildSyntheticRule(f);
                        if (rule != null) {
                            tc.getColumns().put(existingKey != null ? existingKey : colName, rule);
                            genAdded++;
                            details.add(tableKey + "." + colName + " → " + f.suggestedGeneratorType()
                                    + (f.suggestedProvider() != null ? " (" + f.suggestedProvider() + ")" : ""));
                        }
                    }
                }
            }

            if (applyMaskingPolicy && f.strategy() != null) {
                MaskingConfig masking = copy.getMasking();
                if (masking == null) {
                    masking = new MaskingConfig();
                    copy.setMasking(masking);
                }
                Map<String, MaskStrategy> tableMask = masking.getTables()
                        .computeIfAbsent(tableKey, k -> new LinkedHashMap<>());
                if (!tableMask.containsKey(colName) || overwriteExisting) {
                    tableMask.put(colName, f.strategy());
                    maskAdded++;
                }
            }
        }
        return new AutoPiiResult(copy, genAdded, maskAdded, details);
    }

    static ColumnRuleConfig buildSyntheticRule(PiiFinding f) {
        if (f.suggestedGeneratorType() == null) return null;
        ColumnRuleConfig rule = new ColumnRuleConfig();
        return switch (f.suggestedGeneratorType()) {
            case "FAKER" -> {
                rule.setType(GeneratorType.FAKER);
                rule.setProvider(f.suggestedProvider() != null ? f.suggestedProvider() : "lorem.word");
                yield rule;
            }
            case "PATTERN" -> {
                rule.setType(GeneratorType.PATTERN);
                rule.setMask(f.suggestedProvider() != null ? f.suggestedProvider() : "ID-########");
                yield rule;
            }
            case "STRING" -> {
                rule.setType(GeneratorType.STRING);
                rule.setCharset(f.suggestedProvider() != null ? f.suggestedProvider() : "ALPHANUMERIC");
                rule.setMinLength(16);
                rule.setMaxLength(24);
                yield rule;
            }
            default -> null;
        };
    }

    private static TableDef resolveTable(SchemaModel schema, String name) {
        if (schema == null || name == null) return null;
        return schema.findTable(name).orElseGet(() -> schema.allTables().stream()
                .filter(t -> t.id().qualifiedName().equalsIgnoreCase(name)
                        || t.id().sqlName().equalsIgnoreCase(name)
                        || t.id().name().equalsIgnoreCase(name))
                .findFirst().orElse(null));
    }

    private static String findExistingTableKey(ProjectConfig cfg, String qualified, String sqlName, String bare) {
        for (String key : cfg.getTables().keySet()) {
            if (key.equalsIgnoreCase(qualified) || key.equalsIgnoreCase(sqlName) || key.equalsIgnoreCase(bare)) {
                return key;
            }
        }
        return qualified;
    }

    private static TableConfig resolveOrCreateTable(ProjectConfig cfg, String tableKey) {
        for (Map.Entry<String, TableConfig> e : cfg.getTables().entrySet()) {
            if (e.getKey().equalsIgnoreCase(tableKey)) return e.getValue();
        }
        TableConfig tc = new TableConfig();
        cfg.getTables().put(tableKey, tc);
        return tc;
    }

    private static String findColumnKeyCaseInsensitive(Map<String, ColumnRuleConfig> cols, String colName) {
        if (cols == null) return null;
        for (String k : cols.keySet()) {
            if (k.equalsIgnoreCase(colName)) return k;
        }
        return null;
    }
}
