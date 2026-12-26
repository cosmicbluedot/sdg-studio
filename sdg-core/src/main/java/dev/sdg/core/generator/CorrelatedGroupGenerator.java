package dev.sdg.core.generator;

import dev.sdg.core.config.TableConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import net.datafaker.Faker;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * Generates internally consistent tuples for correlated column groups using Datafaker
 * (seeded deterministically per table/run), such as state-matched US addresses
 * and Person Name + derived synthetic Email addresses.
 */
public final class CorrelatedGroupGenerator {

    // RFC 2606 / IANA reserved safe suffixes so generated domains are diverse yet never route to real mailboxes
    private static final List<String> SAFE_EMAIL_SUFFIXES = List.of(
            "example.com", "example.org", "example.net", "test"
    );

    private CorrelatedGroupGenerator() {}

    public static void populateGroup(
            TableConfig.CorrelatedGroupConfig group,
            TableDef table,
            long rowIndex,
            int attempt,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> targetRow
    ) {
        if (group == null || group.getType() == null || group.getColumns() == null) return;
        String type = group.getType().trim().toUpperCase(Locale.ROOT);
        Map<String, String> mapping = group.getColumns();

        switch (type) {
            case "US_ADDRESS" -> {
                String state = faker.address().stateAbbr();
                String city = faker.address().city();
                String rawZip = faker.address().zipCodeByState(state);
                String zip = normalizeFiveDigitZip(rawZip, faker, rng);
                String street = faker.address().streetAddress();

                putIfMapped(mapping, "street", street, table, targetRow);
                putIfMapped(mapping, "streetAddress", street, table, targetRow);
                putIfMapped(mapping, "city", city, table, targetRow);
                putIfMapped(mapping, "state", state, table, targetRow);
                putIfMapped(mapping, "zip", zip, table, targetRow);
            }
            case "PERSON_EMAIL" -> {
                String first = faker.name().firstName();
                String last = faker.name().lastName();
                String firstToken = sanitizeEmailToken(first);
                String lastToken = sanitizeEmailToken(last);
                if (firstToken.isEmpty()) firstToken = "user";
                if (lastToken.isEmpty()) lastToken = "member";

                String domainWord = sanitizeEmailToken(faker.internet().domainWord());
                String suffix = SAFE_EMAIL_SUFFIXES.get(rng.nextInt(SAFE_EMAIL_SUFFIXES.size()));
                String domain = domainWord.isEmpty() ? suffix : domainWord + "." + suffix;

                String sep = rng.nextBoolean() ? "." : "_";
                String disambiguator = (attempt > 0)
                        ? String.valueOf(rowIndex + 1) + "_" + attempt
                        : (rng.nextInt(3) == 0 ? String.valueOf(rng.nextInt(10, 999)) : "");
                String email = firstToken + sep + lastToken + disambiguator + "@" + domain;

                putIfMapped(mapping, "firstName", first, table, targetRow);
                putIfMapped(mapping, "lastName", last, table, targetRow);
                putIfMapped(mapping, "fullName", first + " " + last, table, targetRow);
                putEmailIfMapped(mapping, "email", email, firstToken, lastToken, disambiguator, suffix, table, targetRow);
            }
            case "LOCALE_IDENTITY", "GLOBAL_ADDRESS" -> populateLocaleIdentity(mapping, table, rng, faker, targetRow);
            default -> {
                // Unknown correlated group type is ignored gracefully
            }
        }
    }

    private static void populateLocaleIdentity(
            Map<String, String> mapping,
            TableDef table,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> targetRow
    ) {
        String countryCol = firstMappedCol(mapping, "country", "countryCode");
        Object existingCountry = countryCol != null ? CaseInsensitiveRowView.getCI(targetRow, countryCol) : null;
        LocaleIdentityCatalog.CountryIdentity identity = existingCountry != null
                ? LocaleIdentityCatalog.findByCodeOrName(existingCountry.toString())
                        .orElseGet(() -> LocaleIdentityCatalog.pickRandom(rng))
                : LocaleIdentityCatalog.pickRandom(rng);

        if (existingCountry == null) {
            putIfMapped(mapping, "country", identity.countryCode(), table, targetRow);
            putIfMapped(mapping, "countryCode", identity.countryCode(), table, targetRow);
        }
        putIfMapped(mapping, "countryName", identity.countryName(), table, targetRow);
        putIfMapped(mapping, "currency", identity.currency(), table, targetRow);
        putIfMapped(mapping, "phone", LocaleIdentityCatalog.renderMask(identity.phoneMask(), rng), table, targetRow);
        String postal = LocaleIdentityCatalog.renderMask(identity.postalMask(), rng);
        putIfMapped(mapping, "postal", postal, table, targetRow);
        putIfMapped(mapping, "postalCode", postal, table, targetRow);
        putIfMapped(mapping, "zip", postal, table, targetRow);
        putIfMapped(mapping, "timezone", identity.timezone(), table, targetRow);
        if (!identity.states().isEmpty()) {
            String state = identity.states().get(rng.nextInt(identity.states().size()));
            putIfMapped(mapping, "state", state, table, targetRow);
        }
        putIfMapped(mapping, "locale", identity.localeTag(), table, targetRow);
        if (mapping.containsKey("city")) {
            putIfMapped(mapping, "city", faker.address().city(), table, targetRow);
        }
        if (mapping.containsKey("street") || mapping.containsKey("streetAddress")) {
            String st = faker.address().streetAddress();
            putIfMapped(mapping, "street", st, table, targetRow);
            putIfMapped(mapping, "streetAddress", st, table, targetRow);
        }

        String ibanCol = mapping.get("iban");
        if (ibanCol != null && !ibanCol.isBlank()) {
            ColumnDef col = table.findColumn(ibanCol).orElse(null);
            String actualKey = col != null ? col.name() : ibanCol;
            if (identity.supportsIban()) {
                String iban = LocaleIdentityCatalog.generateIban(identity, rng);
                String fitted = (col != null && col.length() != null && iban.length() > col.length())
                        ? iban.substring(0, col.length()) : iban;
                targetRow.put(actualKey, fitted);
            } else if (col == null || col.nullable()) {
                targetRow.put(actualKey, null);
            } else {
                String acct = identity.countryCode() + "-" + LocaleIdentityCatalog.renderMask("##########", rng);
                String fitted = (col.length() != null && acct.length() > col.length())
                        ? acct.substring(0, col.length()) : acct;
                targetRow.put(actualKey, fitted);
            }
        }
    }

    private static String firstMappedCol(Map<String, String> mapping, String... keys) {
        for (String k : keys) {
            String v = mapping.get(k);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static String normalizeFiveDigitZip(String rawZip, Faker faker, RandomGenerator rng) {
        if (rawZip == null || rawZip.isBlank()) {
            return String.format("%05d", rng.nextInt(10001, 99950));
        }
        String numerified = rawZip.contains("#") ? faker.numerify(rawZip) : rawZip;
        StringBuilder digits = new StringBuilder(numerified.replaceAll("[^0-9]", ""));
        if (digits.length() >= 5) {
            return digits.substring(0, 5);
        }
        if (digits.isEmpty()) {
            return String.format("%05d", rng.nextInt(10001, 99950));
        }
        while (digits.length() < 5) {
            digits.append(rng.nextInt(10));
        }
        return digits.toString();
    }

    private static String sanitizeEmailToken(String raw) {
        if (raw == null) return "";
        return raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static void putEmailIfMapped(
            Map<String, String> mapping,
            String semanticKey,
            String email,
            String firstToken,
            String lastToken,
            String disambiguator,
            String fallbackDomain,
            TableDef table,
            Map<String, Object> targetRow
    ) {
        String colName = mapping.get(semanticKey);
        if (colName == null || colName.isBlank()) return;
        ColumnDef col = table.findColumn(colName).orElse(null);
        String actualKey = col != null ? col.name() : colName;

        String fitted = email;
        if (col != null && col.length() != null && fitted.length() > col.length()) {
            int maxLen = col.length();
            // First try shorter fallback domain while preserving first.last
            fitted = firstToken + "." + lastToken + disambiguator + "@" + fallbackDomain;
            if (fitted.length() > maxLen) {
                int maxLocal = Math.max(1, maxLen - fallbackDomain.length() - 1);
                String local = firstToken + "." + lastToken + disambiguator;
                if (local.length() > maxLocal) {
                    local = local.substring(0, maxLocal);
                }
                fitted = local + "@" + fallbackDomain;
                if (fitted.length() > maxLen) {
                    fitted = fitted.substring(0, maxLen);
                }
            }
        }
        targetRow.put(actualKey, fitted);
    }

    private static void putIfMapped(
            Map<String, String> mapping,
            String semanticKey,
            String value,
            TableDef table,
            Map<String, Object> targetRow
    ) {
        String colName = mapping.get(semanticKey);
        if (colName == null || colName.isBlank()) return;
        ColumnDef col = table.findColumn(colName).orElse(null);
        String actualKey = col != null ? col.name() : colName;
        String fitted = (col != null && col.length() != null && value.length() > col.length())
                ? value.substring(0, col.length())
                : value;
        targetRow.put(actualKey, fitted);
    }
}
