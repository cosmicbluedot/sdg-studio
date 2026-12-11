package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import net.datafaker.Faker;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic column value generator supporting typed rules, masks, regexes, sequences,
 * weighted code sets, ranges, relative/legacy dates, JSON/XML payloads, Datafaker providers,
 * sandboxed SpEL formulas, and boundary edge-case injection.
 */
public final class ColumnValueGenerator {

    private static final String DIGITS = "0123456789";
    private static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijklmnopqrstuvwxyz";
    private static final String ALPHA = UPPER + LOWER;
    private static final String ALPHANUM = ALPHA + DIGITS;
    private static final String ALPHANUM_UPPER = UPPER + DIGITS;

    private static final Pattern PAYLOAD_TOKEN = Pattern.compile("\\{\\{([^}]+)}}");
    private static final LocalDate DEFAULT_START_DATE = LocalDate.of(2020, 1, 1);
    private static final LocalDate DEFAULT_END_DATE = LocalDate.of(2026, 12, 31);

    private final ExpressionParser spelParser = new SpelExpressionParser();
    private final Map<String, Expression> compiledExpressions = new ConcurrentHashMap<>();

    public record GeneratedValue(Object value, boolean edgeCase) {}

    public GeneratedValue generate(
            TableDef table,
            ColumnDef column,
            ColumnRuleConfig rule,
            long rowIndex,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> currentRow,
            double defaultEdgeCaseRate
    ) {
        return generate(table, column, rule, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate,
                LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
    }

    public GeneratedValue generate(
            TableDef table,
            ColumnDef column,
            ColumnRuleConfig rule,
            long rowIndex,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> currentRow,
            double defaultEdgeCaseRate,
            LocalDateTime referenceDateTime
    ) {
        LocalDateTime refTime = referenceDateTime != null
                ? referenceDateTime
                : LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        // 1. Nullability check
        double nullRate = resolveNullRate(column, rule);
        if (column.nullable() && nullRate > 0.0 && rng.nextDouble() < nullRate) {
            return new GeneratedValue(null, false);
        }

        // 2. Edge-case / boundary injection check (only for non-structural rules where safe)
        double edgeRate = (rule != null && rule.getEdgeCaseRate() != null)
                ? rule.getEdgeCaseRate()
                : defaultEdgeCaseRate;
        GeneratorType type = resolveType(column, rule);

        if (edgeRate > 0.0 && isEdgeCaseEligible(type) && rng.nextDouble() < edgeRate) {
            Object boundary = generateEdgeCase(table, column, rule, rng);
            if (boundary != null) {
                return new GeneratedValue(boundary, true);
            }
        }

        // 3. Dispatch typed generator
        Object value = switch (type) {
            case CONSTANT -> coerceValue(rule.getConstantValue(), column, refTime);
            case SEQUENCE -> generateSequence(column, rule, rowIndex);
            case PATTERN -> generatePattern(column, rule, rng);
            case REGEX -> generateRegex(column, rule, faker);
            case STRING -> generateString(column, rule, rng);
            case CODE_SET -> generateCodeSet(column, rule, rng);
            case RANGE -> generateRange(table, column, rule, rng, refTime);
            case RELATIVE_DATE -> generateRelativeDate(column, rule, currentRow, rng);
            case LEGACY_DATE -> generateLegacyDate(column, rule, rng, refTime);
            case PAYLOAD -> generatePayload(column, rule, currentRow, rng, refTime);
            case FAKER -> generateFaker(column, rule, faker, rng);
            case CONDITIONAL -> generateConditional(table, column, rule, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate, refTime);
            case COMPUTED -> generateComputed(column, rule, currentRow, refTime);
            case AUTO -> generateAuto(table, column, rowIndex, rng, faker, currentRow);
        };

        return new GeneratedValue(value, false);
    }

    private GeneratorType resolveType(ColumnDef column, ColumnRuleConfig rule) {
        if (rule == null || rule.getType() == null) {
            return GeneratorType.AUTO;
        }
        return rule.getType();
    }

    private double resolveNullRate(ColumnDef column, ColumnRuleConfig rule) {
        if (!column.nullable()) return 0.0;
        if (rule != null && rule.getNullRate() != null) {
            return Math.clamp(rule.getNullRate(), 0.0, 1.0);
        }
        return 0.0;
    }

    private boolean isEdgeCaseEligible(GeneratorType type) {
        return type == GeneratorType.AUTO
                || type == GeneratorType.STRING
                || type == GeneratorType.RANGE
                || type == GeneratorType.FAKER;
    }

    private Object generateEdgeCase(TableDef table, ColumnDef column, ColumnRuleConfig rule, RandomGenerator rng) {
        List<CheckConstraintDef> checks = table.checkConstraintsForColumn(column.name());
        boolean hasRestrictedCheck = checks.stream()
                .anyMatch(ck -> ck.hasAllowedValues() || ck.hasColumnComparison());
        if (hasRestrictedCheck) return null; // never violate CHECK IN (...) or two-column CHECK

        return switch (column.logicalType()) {
            case STRING, CLOB -> {
                int maxLen = Math.min(column.effectiveMaxLength(40), 120);
                int choice = rng.nextInt(3);
                if (choice == 0 && maxLen >= 7) {
                    yield fitLength("O'Brien", column);
                } else if (choice == 1) {
                    yield "X".repeat(Math.max(1, maxLen));
                } else {
                    yield fitLength("Edge_Case-01!", column);
                }
            }
            case CHAR -> {
                int len = Math.max(1, column.effectiveMaxLength(1));
                yield "Z".repeat(len);
            }
            case INTEGER -> {
                BigDecimal min = effectiveMin(checks, rule, BigDecimal.ZERO);
                BigDecimal max = effectiveMax(checks, rule, BigDecimal.valueOf(100000));
                yield rng.nextBoolean() ? min.intValue() : max.intValue();
            }
            case BIGINT -> {
                BigDecimal min = effectiveMin(checks, rule, BigDecimal.ZERO);
                BigDecimal max = effectiveMax(checks, rule, BigDecimal.valueOf(1_000_000L));
                yield rng.nextBoolean() ? min.longValue() : max.longValue();
            }
            case DECIMAL -> {
                int scale = resolveScale(column, rule);
                BigDecimal min = effectiveMin(checks, rule, BigDecimal.ZERO);
                BigDecimal max = effectiveMax(checks, rule, BigDecimal.valueOf(9999.99));
                BigDecimal picked = rng.nextBoolean() ? min : max;
                yield picked.setScale(scale, RoundingMode.HALF_UP);
            }
            case DATE -> LocalDate.of(2024, 2, 29); // leap day boundary
            case TIMESTAMP -> LocalDateTime.of(2024, 2, 29, 23, 59, 59);
            default -> null;
        };
    }

    private Object generateSequence(ColumnDef column, ColumnRuleConfig rule, long rowIndex) {
        long start = rule.getStart() != null ? rule.getStart() : 1L;
        long step = rule.getStep() != null ? rule.getStep() : 1L;
        long val = start + (rowIndex * step);

        if (rule.getFormat() != null && !rule.getFormat().isBlank()) {
            String formatted = String.format(Locale.ROOT, rule.getFormat(), val);
            return fitLength(formatted, column);
        }
        return switch (column.logicalType()) {
            case INTEGER -> (int) val;
            case BIGINT -> val;
            case DECIMAL -> BigDecimal.valueOf(val);
            default -> fitLength(Long.toString(val), column);
        };
    }

    private Object generatePattern(ColumnDef column, ColumnRuleConfig rule, RandomGenerator rng) {
        String mask = rule.getMask() != null ? rule.getMask() : "########";
        StringBuilder sb = new StringBuilder(mask.length());
        for (int i = 0; i < mask.length(); i++) {
            char ch = mask.charAt(i);
            switch (ch) {
                case '#' -> sb.append(DIGITS.charAt(rng.nextInt(DIGITS.length())));
                case '?' -> sb.append(UPPER.charAt(rng.nextInt(UPPER.length())));
                case 'a' -> sb.append(LOWER.charAt(rng.nextInt(LOWER.length())));
                case '*' -> sb.append(ALPHANUM_UPPER.charAt(rng.nextInt(ALPHANUM_UPPER.length())));
                default -> sb.append(ch);
            }
        }
        return coerceValue(fitLength(sb.toString(), column), column);
    }

    private Object generateRegex(ColumnDef column, ColumnRuleConfig rule, Faker faker) {
        String regex = rule.getRegex() != null ? rule.getRegex() : "[A-Z]{3}[0-9]{5}";
        String value = faker.regexify(regex);
        return coerceValue(fitLength(value, column), column);
    }

    private Object generateString(ColumnDef column, ColumnRuleConfig rule, RandomGenerator rng) {
        int colMax = column.effectiveMaxLength(32);
        int maxLen = rule.getMaxLength() != null ? Math.min(rule.getMaxLength(), colMax) : colMax;
        int minLen = rule.getMinLength() != null ? Math.min(rule.getMinLength(), maxLen) : Math.min(4, maxLen);
        int len = (minLen >= maxLen) ? maxLen : rng.nextInt(minLen, maxLen + 1);
        String chars = resolveCharset(rule.getCharset());
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(chars.charAt(rng.nextInt(chars.length())));
        }
        return sb.toString();
    }

    private Object generateCodeSet(ColumnDef column, ColumnRuleConfig rule, RandomGenerator rng) {
        List<ColumnRuleConfig.WeightedValue> values = rule.getValues();
        if (values == null || values.isEmpty()) {
            return generateAuto(null, column, 0, rng, null, null);
        }
        int totalWeight = 0;
        for (ColumnRuleConfig.WeightedValue wv : values) {
            totalWeight += Math.max(1, wv.getWeight());
        }
        int roll = rng.nextInt(totalWeight);
        int acc = 0;
        String picked = values.getFirst().getValue();
        for (ColumnRuleConfig.WeightedValue wv : values) {
            acc += Math.max(1, wv.getWeight());
            if (roll < acc) {
                picked = wv.getValue();
                break;
            }
        }
        return coerceValue(picked, column);
    }

    private Object generateRange(
            TableDef table,
            ColumnDef column,
            ColumnRuleConfig rule,
            RandomGenerator rng,
            LocalDateTime refTime
    ) {
        if (column.logicalType() == LogicalType.DATE || column.logicalType() == LogicalType.TIMESTAMP) {
            boolean subDay = column.logicalType() == LogicalType.TIMESTAMP
                    && (DynamicDateParser.hasTimePrecision(rule.getStartDate())
                    || DynamicDateParser.hasTimePrecision(rule.getEndDate()));
            if (subDay) {
                LocalDateTime startTs = (rule.getStartDate() != null && !rule.getStartDate().isBlank())
                        ? DynamicDateParser.parseDateTime(rule.getStartDate(), refTime, LocalTime.MIN)
                        : LocalDateTime.of(DEFAULT_START_DATE, LocalTime.MIN);
                LocalDateTime endTs = (rule.getEndDate() != null && !rule.getEndDate().isBlank())
                        ? DynamicDateParser.parseDateTime(rule.getEndDate(), refTime, LocalTime.of(23, 59, 59))
                        : refTime;
                if (startTs.isAfter(endTs)) {
                    LocalDateTime tmp = startTs;
                    startTs = endTs;
                    endTs = tmp;
                }
                long spanSec = Math.max(1L, ChronoUnit.SECONDS.between(startTs, endTs) + 1L);
                return startTs.plusSeconds(rng.nextLong(spanSec));
            }
            LocalDate refDate = refTime.toLocalDate();
            LocalDate start = (rule.getStartDate() != null && !rule.getStartDate().isBlank())
                    ? DynamicDateParser.parseDate(rule.getStartDate(), refDate)
                    : DEFAULT_START_DATE;
            LocalDate end = (rule.getEndDate() != null && !rule.getEndDate().isBlank())
                    ? DynamicDateParser.parseDate(rule.getEndDate(), refDate)
                    : DEFAULT_END_DATE;
            if (start.isAfter(end)) {
                LocalDate tmp = start;
                start = end;
                end = tmp;
            }
            LocalDate picked = sampleDateInRange(start, end, rule.getDistribution(), Boolean.TRUE.equals(rule.getBusinessDaysOnly()), rng);
            if (column.logicalType() == LogicalType.TIMESTAMP) {
                return LocalDateTime.of(picked, LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60)));
            }
            return picked;
        }

        List<CheckConstraintDef> checks = table != null ? table.checkConstraintsForColumn(column.name()) : List.of();
        BigDecimal min = effectiveMin(checks, rule, BigDecimal.ZERO);
        BigDecimal max = effectiveMax(checks, rule, BigDecimal.valueOf(10000));
        if (min.compareTo(max) > 0) {
            BigDecimal tmp = min;
            min = max;
            max = tmp;
        }

        double sampled = sampleNumericInRange(min.doubleValue(), max.doubleValue(), rule, rng);

        return switch (column.logicalType()) {
            case INTEGER -> (int) Math.round(sampled);
            case BIGINT -> Math.round(sampled);
            case DOUBLE -> sampled;
            case DECIMAL -> {
                int scale = resolveScale(column, rule);
                BigDecimal val = BigDecimal.valueOf(sampled);
                if (val.compareTo(min) < 0) val = min;
                if (val.compareTo(max) > 0) val = max;
                yield val.setScale(scale, RoundingMode.HALF_UP);
            }
            default -> {
                long picked = Math.round(sampled);
                yield fitLength(Long.toString(picked), column);
            }
        };
    }

    private static double sampleNumericInRange(double min, double max, ColumnRuleConfig rule, RandomGenerator rng) {
        if (min >= max) return min;
        String dist = rule != null && rule.getDistribution() != null
                ? rule.getDistribution().trim().toUpperCase(Locale.ROOT)
                : "UNIFORM";
        return switch (dist) {
            case "NORMAL", "GAUSSIAN" -> {
                double mean = (rule.getMean() != null) ? rule.getMean().doubleValue() : (min + max) / 2.0;
                double std = (rule.getStdDev() != null && rule.getStdDev().doubleValue() > 0)
                        ? rule.getStdDev().doubleValue()
                        : Math.max(1e-6, (max - min) / 6.0);
                double val = mean + rng.nextGaussian() * std;
                yield Math.clamp(val, min, max);
            }
            case "LOG_NORMAL", "LOGNORMAL", "SKEWED" -> {
                // Right-skewed positive distribution mapped cleanly into [min, max]
                double g = rng.nextGaussian() * 0.65;
                double frac = Math.min(1.0, Math.exp(g - 1.2));
                yield Math.clamp(min + frac * (max - min), min, max);
            }
            default -> min + rng.nextDouble() * (max - min);
        };
    }

    private static LocalDate sampleDateInRange(
            LocalDate start,
            LocalDate end,
            String distribution,
            boolean businessDaysOnly,
            RandomGenerator rng
    ) {
        long span = Math.max(1L, ChronoUnit.DAYS.between(start, end) + 1L);
        long offset;
        if ("RECENT_WEIGHTED".equalsIgnoreCase(distribution) && span > 1) {
            // Exponential recency skew: higher probability near endDate, tapering back to startDate
            double u = Math.max(1e-9, rng.nextDouble());
            double backFrac = Math.min(1.0, -Math.log(u) / 3.5);
            offset = Math.clamp(Math.round((1.0 - backFrac) * (span - 1)), 0L, span - 1);
        } else {
            offset = rng.nextLong(span);
        }
        LocalDate picked = start.plusDays(offset);
        return businessDaysOnly ? snapToBusinessDay(picked, start, end) : picked;
    }

    private static LocalDate snapToBusinessDay(LocalDate d, LocalDate min, LocalDate max) {
        DayOfWeek dow = d.getDayOfWeek();
        if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) return d;
        LocalDate friday = dow == DayOfWeek.SATURDAY ? d.minusDays(1) : d.minusDays(2);
        LocalDate monday = dow == DayOfWeek.SATURDAY ? d.plusDays(2) : d.plusDays(1);
        if (!friday.isBefore(min)) return friday;
        if (!monday.isAfter(max)) return monday;
        return d;
    }

    private Object generateRelativeDate(
            ColumnDef column,
            ColumnRuleConfig rule,
            Map<String, Object> currentRow,
            RandomGenerator rng
    ) {
        LocalDate baseDate = DEFAULT_START_DATE;
        if (rule.getAfterColumn() != null) {
            Object baseVal = lookupCaseInsensitive(currentRow, rule.getAfterColumn());
            if (baseVal instanceof LocalDate ld) {
                baseDate = ld;
            } else if (baseVal instanceof LocalDateTime ldt) {
                baseDate = ldt.toLocalDate();
            } else if (baseVal instanceof String s && s.length() >= 10) {
                try {
                    baseDate = LocalDate.parse(s.substring(0, 10));
                } catch (Exception ignored) {
                    // keep fallback
                }
            }
        }
        int minDays = rule.getMinDays() != null ? rule.getMinDays() : 1;
        int maxDays = rule.getMaxDays() != null ? Math.max(minDays, rule.getMaxDays()) : minDays + 30;
        long offset = rng.nextInt(minDays, maxDays + 1);
        LocalDate result = baseDate.plusDays(offset);
        if (Boolean.TRUE.equals(rule.getBusinessDaysOnly())) {
            while (result.getDayOfWeek() == DayOfWeek.SATURDAY || result.getDayOfWeek() == DayOfWeek.SUNDAY) {
                result = result.plusDays(1);
            }
        }
        if (column.logicalType() == LogicalType.TIMESTAMP) {
            return LocalDateTime.of(result, LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60)));
        }
        return result;
    }

    private Object generateLegacyDate(
            ColumnDef column,
            ColumnRuleConfig rule,
            RandomGenerator rng,
            LocalDateTime refTime
    ) {
        LocalDate refDate = refTime.toLocalDate();
        LocalDate start = (rule.getStartDate() != null && !rule.getStartDate().isBlank())
                ? DynamicDateParser.parseDate(rule.getStartDate(), refDate)
                : DEFAULT_START_DATE;
        LocalDate end = (rule.getEndDate() != null && !rule.getEndDate().isBlank())
                ? DynamicDateParser.parseDate(rule.getEndDate(), refDate)
                : DEFAULT_END_DATE;
        if (start.isAfter(end)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }
        LocalDate date = sampleDateInRange(start, end, rule.getDistribution(), Boolean.TRUE.equals(rule.getBusinessDaysOnly()), rng);
        String pattern = (rule.getFormat() != null && !rule.getFormat().isBlank()) ? rule.getFormat() : "yyyyMMdd";
        String formatted = DateTimeFormatter.ofPattern(pattern).format(date);

        boolean asNumber = Boolean.TRUE.equals(rule.getAsNumber())
                || column.logicalType() == LogicalType.INTEGER
                || column.logicalType() == LogicalType.BIGINT
                || column.logicalType() == LogicalType.DECIMAL;
        if (asNumber) {
            return switch (column.logicalType()) {
                case INTEGER -> Integer.parseInt(formatted);
                case BIGINT -> Long.parseLong(formatted);
                case DECIMAL -> new BigDecimal(formatted);
                default -> Integer.parseInt(formatted);
            };
        }
        return fitLength(formatted, column);
    }

    private Object generatePayload(
            ColumnDef column,
            ColumnRuleConfig rule,
            Map<String, Object> currentRow,
            RandomGenerator rng,
            LocalDateTime refTime
    ) {
        String template = rule.getPayloadTemplate();
        if (template == null || template.isBlank()) {
            template = "XML".equalsIgnoreCase(rule.getPayloadFormat())
                    ? "<payload><id>{{int:1000,9999}}</id><status>{{enum:OK,WARN}}</status></payload>"
                    : "{\"id\":{{int:1000,9999}},\"status\":\"{{enum:OK,WARN}}\"}";
        }
        Matcher m = PAYLOAD_TOKEN.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String token = m.group(1).trim();
            String replacement = evaluatePayloadToken(token, currentRow, rng, refTime);
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return fitLength(sb.toString(), column);
    }

    private String evaluatePayloadToken(String token, Map<String, Object> currentRow, RandomGenerator rng, LocalDateTime refTime) {
        if (token.startsWith("enum:")) {
            String[] opts = token.substring(5).split(",");
            return opts[rng.nextInt(opts.length)].trim();
        }
        if (token.startsWith("int:")) {
            String[] bounds = token.substring(4).split(",");
            int min = Integer.parseInt(bounds[0].trim());
            int max = bounds.length > 1 ? Integer.parseInt(bounds[1].trim()) : min + 100;
            return Integer.toString(rng.nextInt(min, max + 1));
        }
        if (token.equalsIgnoreCase("uuid")) {
            return new UUID(rng.nextLong(), rng.nextLong()).toString();
        }
        if (token.equalsIgnoreCase("date")) {
            return DEFAULT_START_DATE.plusDays(rng.nextInt(2000)).toString();
        }
        if (token.toLowerCase(Locale.ROOT).startsWith("date:")) {
            return DynamicDateParser.parseDate(token.substring(5).trim(), refTime.toLocalDate()).toString();
        }
        if (token.startsWith("row.")) {
            Object val = lookupCaseInsensitive(currentRow, token.substring(4));
            return val == null ? "" : val.toString();
        }
        return token;
    }

    private Object generateFaker(ColumnDef column, ColumnRuleConfig rule, Faker faker, RandomGenerator rng) {
        String provider = rule.getProvider() != null ? rule.getProvider().trim() : "lorem.word";
        String val = switch (provider.toLowerCase(Locale.ROOT)) {
            case "name.firstname", "person.firstname" -> faker.name().firstName();
            case "name.lastname", "person.lastname" -> faker.name().lastName();
            case "name.fullname", "person.fullname" -> faker.name().fullName();
            case "internet.emailaddress", "internet.email" -> faker.internet().emailAddress();
            case "company.name" -> faker.company().name();
            case "commerce.productname" -> faker.commerce().productName();
            case "address.city" -> faker.address().city();
            case "address.stateabbr", "address.state" -> faker.address().stateAbbr();
            case "address.zipcode" -> faker.address().zipCode();
            case "phone.phonenumber", "phonenumber.phonenumber" -> faker.phoneNumber().phoneNumber();
            case "lorem.sentence" -> faker.lorem().sentence(6);
            case "lorem.word" -> faker.lorem().word();
            case "finance.iban" -> faker.finance().iban();
            case "finance.luhncard" -> generateLuhnTestCard(rng);
            case "finance.routingnumber" -> generateAbaRoutingNumber(rng);
            case "id.testssn" -> String.format("9%02d-%02d-%04d", rng.nextInt(100), rng.nextInt(1, 99), rng.nextInt(1, 9999));
            case "id.testein" -> String.format("99-%07d", rng.nextInt(1_000_000, 9_999_999));
            default -> faker.expression("#{" + provider + "}");
        };
        return coerceValue(fitLength(val, column), column);
    }

    private static String generateLuhnTestCard(RandomGenerator rng) {
        // Synthetic 16-digit Visa-format test card starting with 4242 + Luhn check digit
        int[] digits = new int[16];
        digits[0] = 4; digits[1] = 2; digits[2] = 4; digits[3] = 2;
        for (int i = 4; i < 15; i++) digits[i] = rng.nextInt(10);
        int sum = 0;
        for (int i = 0; i < 15; i++) {
            int d = digits[14 - i];
            if (i % 2 == 0) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
        }
        digits[15] = (10 - (sum % 10)) % 10;
        StringBuilder sb = new StringBuilder(16);
        for (int d : digits) sb.append(d);
        return sb.toString();
    }

    private static String generateAbaRoutingNumber(RandomGenerator rng) {
        int[] d = new int[9];
        int prefix = rng.nextInt(1, 13); // 01..12 Federal Reserve districts
        d[0] = prefix / 10;
        d[1] = prefix % 10;
        for (int i = 2; i < 8; i++) d[i] = rng.nextInt(10);
        int weighted = 3 * (d[0] + d[3] + d[6]) + 7 * (d[1] + d[4] + d[7]) + (d[2] + d[5]);
        d[8] = (10 - (weighted % 10)) % 10;
        StringBuilder sb = new StringBuilder(9);
        for (int x : d) sb.append(x);
        return sb.toString();
    }

    private Object generateConditional(
            TableDef table,
            ColumnDef column,
            ColumnRuleConfig rule,
            long rowIndex,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> currentRow,
            double defaultEdgeCaseRate,
            LocalDateTime refTime
    ) {
        boolean matched = false;
        if (rule.getWhen() != null && !rule.getWhen().isBlank()) {
            Object eval = evalSpel(rule.getWhen(), currentRow);
            matched = Boolean.TRUE.equals(eval);
        }
        ColumnRuleConfig branch = matched ? rule.getThenRule() : rule.getElseRule();
        if (branch == null) {
            return column.nullable() ? null : generateAuto(table, column, rowIndex, rng, faker, currentRow);
        }
        return generate(table, column, branch, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate, refTime).value();
    }

    private Object generateComputed(ColumnDef column, ColumnRuleConfig rule, Map<String, Object> currentRow, LocalDateTime refTime) {
        if (rule.getExpression() == null || rule.getExpression().isBlank()) {
            return null;
        }
        Object result = evalSpel(rule.getExpression(), currentRow);
        return coerceValue(result, column, refTime);
    }

    private Object evalSpel(String expressionText, Map<String, Object> currentRow) {
        Expression expr = compiledExpressions.computeIfAbsent(expressionText, spelParser::parseExpression);
        SimpleEvaluationContext ctx = SimpleEvaluationContext.forReadOnlyDataBinding().build();
        // Expose case-insensitive lookup map as #row
        Map<String, Object> rowView = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        rowView.putAll(currentRow);
        ctx.setVariable("row", rowView);
        return expr.getValue(ctx);
    }

    private Object generateAuto(
            TableDef table,
            ColumnDef column,
            long rowIndex,
            RandomGenerator rng,
            Faker faker,
            Map<String, Object> currentRow
    ) {
        // 1. Honor parsed SQL CHECK constraints (IN / ENUM, two-column comparisons, and numeric ranges) automatically
        if (table != null) {
            List<CheckConstraintDef> checks = table.checkConstraintsForColumn(column.name());
            for (CheckConstraintDef ck : checks) {
                if (ck.hasAllowedValues()) {
                    String picked = ck.allowedValues().get(rng.nextInt(ck.allowedValues().size()));
                    return coerceValue(picked, column);
                }
                if (ck.hasColumnComparison() && currentRow != null) {
                    Object baseVal = lookupCaseInsensitive(currentRow, ck.comparedColumn());
                    Object relative = generateRelativeToColumn(column, baseVal, ck.comparisonOp(), rng);
                    if (relative != null) {
                        return relative;
                    }
                }
                if (ck.hasNumericRange() && (column.logicalType() == LogicalType.INTEGER
                        || column.logicalType() == LogicalType.BIGINT
                        || column.logicalType() == LogicalType.DECIMAL
                        || column.logicalType() == LogicalType.DOUBLE)) {
                    ColumnRuleConfig syntheticRange = new ColumnRuleConfig();
                    syntheticRange.setType(GeneratorType.RANGE);
                    syntheticRange.setMin(ck.minValue() != null ? ck.minValue() : BigDecimal.ZERO);
                    syntheticRange.setMax(ck.maxValue() != null ? ck.maxValue() : BigDecimal.valueOf(10000));
                    return generateRange(table, column, syntheticRange, rng, LocalDateTime.now());
                }
            }
        }

        // 2. Column-name heuristics for realistic string defaults
        if (column.logicalType() == LogicalType.STRING || column.logicalType() == LogicalType.CHAR) {
            String upper = column.name().toUpperCase(Locale.ROOT);
            if (faker != null) {
                if (upper.contains("EMAIL")) return fitLength(faker.internet().emailAddress(), column);
                if (upper.equals("FIRST_NAME") || upper.equals("FIRSTNAME")) return fitLength(faker.name().firstName(), column);
                if (upper.equals("LAST_NAME") || upper.equals("LASTNAME")) return fitLength(faker.name().lastName(), column);
                if (upper.equals("FULL_NAME") || upper.equals("FULLNAME")) return fitLength(faker.name().fullName(), column);
                if (upper.contains("CITY")) return fitLength(faker.address().city(), column);
                if (upper.equals("STATE") || upper.equals("STATE_CODE") || upper.equals("STATECODE")) return fitLength(faker.address().stateAbbr(), column);
                if (upper.contains("ZIP") || upper.contains("POSTAL")) return fitLength(String.format("%05d", rng.nextInt(10000, 99999)), column);
                if (upper.contains("PHONE")) return fitLength(String.format("%03d-%03d-%04d", rng.nextInt(200, 999), rng.nextInt(200, 999), rng.nextInt(1000, 9999)), column);
            }
        }

        // 3. Fallback by normalized LogicalType
        return switch (column.logicalType()) {
            case INTEGER -> (int) (column.identity() ? (rowIndex + 1) : rng.nextInt(1, 100_000));
            case BIGINT -> column.identity() ? (rowIndex + 1L) : rng.nextLong(1L, 1_000_000L);
            case DECIMAL -> {
                int scale = resolveScale(column, null);
                int maxIntDigits = (column.precision() != null)
                        ? Math.max(1, Math.min(6, column.precision() - scale))
                        : 4;
                long maxWhole = (long) Math.pow(10, maxIntDigits) - 1;
                double raw = rng.nextDouble() * maxWhole;
                yield BigDecimal.valueOf(raw).setScale(scale, RoundingMode.HALF_UP);
            }
            case DOUBLE -> Math.round(rng.nextDouble() * 10_000.0 * 100.0) / 100.0;
            case BOOLEAN -> rng.nextBoolean();
            case DATE -> DEFAULT_START_DATE.plusDays(rng.nextInt(2400));
            case TIME -> LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60));
            case TIMESTAMP -> LocalDateTime.of(
                    DEFAULT_START_DATE.plusDays(rng.nextInt(2400)),
                    LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60))
            );
            case UUID -> new UUID(rng.nextLong(), rng.nextLong()).toString();
            case JSON -> "{\"seq\":" + (rowIndex + 1) + "}";
            case XML -> "<item id=\"" + (rowIndex + 1) + "\"/>";
            case BINARY -> new byte[]{(byte) rng.nextInt(256), (byte) rng.nextInt(256)};
            case CHAR -> {
                int len = Math.max(1, Math.min(column.effectiveMaxLength(4), 16));
                yield randomChars(ALPHANUM_UPPER, len, rng);
            }
            case STRING, CLOB -> {
                int maxLen = Math.min(column.effectiveMaxLength(20), 24);
                int len = Math.max(1, Math.min(maxLen, 8));
                yield randomChars(ALPHANUM, len, rng);
            }
        };
    }

    private static Object generateRelativeToColumn(
            ColumnDef column,
            Object baseVal,
            String op,
            RandomGenerator rng
    ) {
        if (baseVal == null || op == null) return null;
        boolean after = op.startsWith(">");
        boolean strict = op.length() == 1;
        int minDelta = strict ? 1 : 0;

        if (baseVal instanceof LocalDate d && column.logicalType() == LogicalType.DATE) {
            int days = rng.nextInt(minDelta, 31);
            return after ? d.plusDays(days) : d.minusDays(days);
        }
        if (baseVal instanceof LocalDateTime dt && column.logicalType() == LogicalType.TIMESTAMP) {
            int minutes = rng.nextInt(minDelta, 43_200);
            return after ? dt.plusMinutes(minutes) : dt.minusMinutes(minutes);
        }
        if (baseVal instanceof LocalTime t && column.logicalType() == LogicalType.TIME) {
            int mins = rng.nextInt(minDelta, 120);
            return after ? t.plusMinutes(mins) : t.minusMinutes(mins);
        }
        if (baseVal instanceof Number n) {
            return switch (column.logicalType()) {
                case INTEGER -> {
                    int delta = rng.nextInt(minDelta, 100);
                    yield after ? n.intValue() + delta : n.intValue() - delta;
                }
                case BIGINT -> {
                    long delta = rng.nextLong(minDelta, 100);
                    yield after ? n.longValue() + delta : n.longValue() - delta;
                }
                case DECIMAL -> {
                    BigDecimal bd = (n instanceof BigDecimal b) ? b : BigDecimal.valueOf(n.doubleValue());
                    int scale = column.scale() != null ? column.scale() : 2;
                    BigDecimal delta = BigDecimal.valueOf(rng.nextDouble(minDelta, 100.0))
                            .setScale(scale, RoundingMode.HALF_UP);
                    if (strict && delta.compareTo(BigDecimal.ZERO) == 0) {
                        delta = BigDecimal.ONE.movePointLeft(scale);
                    }
                    yield (after ? bd.add(delta) : bd.subtract(delta)).setScale(scale, RoundingMode.HALF_UP);
                }
                case DOUBLE -> {
                    double delta = Math.round(rng.nextDouble(minDelta, 100.0) * 100.0) / 100.0;
                    if (strict && delta == 0.0) delta = 0.01;
                    yield after ? n.doubleValue() + delta : n.doubleValue() - delta;
                }
                default -> null;
            };
        }
        return null;
    }

    private static Object coerceValue(Object val, ColumnDef column) {
        return coerceValue(val, column, LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
    }

    private static Object coerceValue(Object val, ColumnDef column, LocalDateTime refTime) {
        if (val == null) return null;
        return switch (column.logicalType()) {
            case INTEGER -> val instanceof Number n ? n.intValue() : Integer.parseInt(val.toString().trim());
            case BIGINT -> val instanceof Number n ? n.longValue() : Long.parseLong(val.toString().trim());
            case DECIMAL -> {
                BigDecimal bd = (val instanceof BigDecimal b) ? b : new BigDecimal(val.toString().trim());
                int scale = column.scale() != null ? column.scale() : bd.scale();
                yield bd.setScale(scale, RoundingMode.HALF_UP);
            }
            case DOUBLE -> val instanceof Number n ? n.doubleValue() : Double.parseDouble(val.toString().trim());
            case BOOLEAN -> val instanceof Boolean b ? b : Boolean.parseBoolean(val.toString().trim());
            case DATE -> val instanceof LocalDate d ? d : DynamicDateParser.parseDate(val.toString().trim(), refTime.toLocalDate());
            case TIMESTAMP -> val instanceof LocalDateTime dt
                    ? dt
                    : DynamicDateParser.parseDateTime(val.toString().trim(), refTime, LocalTime.MIDNIGHT);
            default -> fitLength(val.toString(), column);
        };
    }

    private static String fitLength(String value, ColumnDef column) {
        if (value == null) return null;
        if (column.length() != null && column.length() > 0 && value.length() > column.length()) {
            return value.substring(0, column.length());
        }
        return value;
    }

    private static String resolveCharset(String charset) {
        if (charset == null) return ALPHANUM;
        return switch (charset.trim().toUpperCase(Locale.ROOT)) {
            case "ALPHA" -> ALPHA;
            case "UPPERCASE", "UPPER" -> UPPER;
            case "LOWERCASE", "LOWER" -> LOWER;
            case "NUMERIC", "DIGITS" -> DIGITS;
            case "ALPHANUMERIC_UPPER" -> ALPHANUM_UPPER;
            default -> ALPHANUM;
        };
    }

    private static int resolveScale(ColumnDef column, ColumnRuleConfig rule) {
        if (rule != null && rule.getScale() != null) return rule.getScale();
        return column.scale() != null ? column.scale() : 2;
    }

    private static BigDecimal effectiveMin(List<CheckConstraintDef> checks, ColumnRuleConfig rule, BigDecimal fallback) {
        BigDecimal res = (rule != null && rule.getMin() != null) ? rule.getMin() : null;
        for (CheckConstraintDef ck : checks) {
            if (ck.minValue() != null && (res == null || ck.minValue().compareTo(res) > 0)) {
                res = ck.minValue();
            }
        }
        return res != null ? res : fallback;
    }

    private static BigDecimal effectiveMax(List<CheckConstraintDef> checks, ColumnRuleConfig rule, BigDecimal fallback) {
        BigDecimal res = (rule != null && rule.getMax() != null) ? rule.getMax() : null;
        for (CheckConstraintDef ck : checks) {
            if (ck.maxValue() != null && (res == null || ck.maxValue().compareTo(res) < 0)) {
                res = ck.maxValue();
            }
        }
        return res != null ? res : fallback;
    }

    private static String randomChars(String alphabet, int length, RandomGenerator rng) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(alphabet.charAt(rng.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    private static Object lookupCaseInsensitive(Map<String, Object> map, String key) {
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }
}
