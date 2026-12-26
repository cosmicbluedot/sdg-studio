package dev.sdg.core.generator;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses fixed ISO dates/timestamps as well as dynamic relative-to-today date expressions such as:
 * <ul>
 *   <li>{@code TODAY}, {@code CURRENT_DATE}, {@code NOW}, {@code CURRENT_TIMESTAMP}</li>
 *   <li>{@code START_OF_MONTH}, {@code END_OF_MONTH}, {@code START_OF_YEAR}, {@code END_OF_YEAR}</li>
 *   <li>Offsets with {@code +}/{@code -} and units {@code d/days}, {@code w/weeks}, {@code m/months},
 *       {@code y/years}, {@code h/hours}, {@code min/minutes} (bare integer defaults to days), e.g.
 *       {@code TODAY-1}, {@code TODAY-1d}, {@code TODAY-5m}, {@code TODAY - 5 months},
 *       {@code TODAY+30d}, {@code NOW-24h}, {@code START_OF_MONTH-3m}</li>
 * </ul>
 */
public final class DynamicDateParser {

    private static final Pattern DYNAMIC_ANCHOR = Pattern.compile(
            "(?i)^\\s*(TODAY|CURRENT_DATE|NOW|CURRENT_TIMESTAMP|START_OF_MONTH|END_OF_MONTH|START_OF_YEAR|END_OF_YEAR)(.*)$");

    private static final Pattern OFFSET_TERM = Pattern.compile(
            "(?i)\\s*+([+-])\\s*+(\\d++)\\s*+(years?|yrs?|y|minutes?|mins?|min|months?|mons?|mo|m|weeks?|wks?|w|days?|d|hours?|hrs?|h)?\\s*+");

    private DynamicDateParser() {}

    /**
     * Resolves an expression to a {@link LocalDate} anchored at {@code referenceDate}.
     */
    public static LocalDate parseDate(String expr, LocalDate referenceDate) {
        if (expr == null || expr.isBlank()) {
            throw new IllegalArgumentException("Date expression is blank");
        }
        String trimmed = expr.trim();
        LocalDate ref = referenceDate != null ? referenceDate : LocalDate.now();

        Matcher m = DYNAMIC_ANCHOR.matcher(trimmed);
        if (m.matches()) {
            String anchor = m.group(1).toUpperCase(Locale.ROOT);
            String remainder = m.group(2).trim();
            LocalDate base = switch (anchor) {
                case "TODAY", "CURRENT_DATE", "NOW", "CURRENT_TIMESTAMP" -> ref;
                case "START_OF_MONTH" -> ref.withDayOfMonth(1);
                case "END_OF_MONTH" -> ref.withDayOfMonth(ref.lengthOfMonth());
                case "START_OF_YEAR" -> ref.withDayOfYear(1);
                case "END_OF_YEAR" -> LocalDate.of(ref.getYear(), 12, 31);
                default -> throw new IllegalArgumentException("Unknown date anchor: " + anchor);
            };
            if (remainder.isEmpty()) {
                return base;
            }
            return applyDateOffsets(base, remainder, trimmed);
        }

        // Fixed ISO date (or ISO timestamp prefix)
        if (trimmed.length() >= 10 && trimmed.charAt(4) == '-' && trimmed.charAt(7) == '-') {
            return LocalDate.parse(trimmed.substring(0, 10));
        }
        return LocalDate.parse(trimmed);
    }

    /**
     * Resolves an expression to a {@link LocalDateTime} anchored at {@code referenceDateTime}.
     */
    public static LocalDateTime parseDateTime(String expr, LocalDateTime referenceDateTime, LocalTime defaultTime) {
        if (expr == null || expr.isBlank()) {
            throw new IllegalArgumentException("Timestamp expression is blank");
        }
        String trimmed = expr.trim();
        LocalDateTime ref = referenceDateTime != null
                ? referenceDateTime
                : LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        LocalTime fallbackTime = defaultTime != null ? defaultTime : LocalTime.MIDNIGHT;

        Matcher m = DYNAMIC_ANCHOR.matcher(trimmed);
        if (m.matches()) {
            String anchor = m.group(1).toUpperCase(Locale.ROOT);
            String remainder = m.group(2).trim();
            LocalDateTime base = switch (anchor) {
                case "NOW", "CURRENT_TIMESTAMP" -> ref;
                case "TODAY", "CURRENT_DATE" -> LocalDateTime.of(ref.toLocalDate(), fallbackTime);
                case "START_OF_MONTH" -> LocalDateTime.of(ref.toLocalDate().withDayOfMonth(1), fallbackTime);
                case "END_OF_MONTH" -> LocalDateTime.of(
                        ref.toLocalDate().withDayOfMonth(ref.toLocalDate().lengthOfMonth()), fallbackTime);
                case "START_OF_YEAR" -> LocalDateTime.of(ref.toLocalDate().withDayOfYear(1), fallbackTime);
                case "END_OF_YEAR" -> LocalDateTime.of(LocalDate.of(ref.getYear(), 12, 31), fallbackTime);
                default -> throw new IllegalArgumentException("Unknown timestamp anchor: " + anchor);
            };
            if (remainder.isEmpty()) {
                return base;
            }
            return applyDateTimeOffsets(base, remainder, trimmed);
        }

        // Fixed ISO timestamp ("2026-01-15T12:30:00" or "2026-01-15 12:30:00") or ISO date ("2026-01-15")
        if (trimmed.length() == 10) {
            return LocalDateTime.of(LocalDate.parse(trimmed), fallbackTime);
        }
        return LocalDateTime.parse(trimmed.replace(' ', 'T'));
    }

    /**
     * Returns {@code true} if the expression uses sub-day time anchors or units ({@code NOW}, {@code h}, {@code min}).
     */
    public static boolean hasTimePrecision(String expr) {
        if (expr == null) return false;
        String upper = expr.trim().toUpperCase(Locale.ROOT);
        return upper.startsWith("NOW")
                || upper.startsWith("CURRENT_TIMESTAMP")
                || upper.contains("T")
                || upper.matches(".*\\d+\\s*(H|HR|HRS|HOUR|HOURS|MIN|MINS|MINUTE|MINUTES)\\b.*");
    }

    public static boolean isValid(String expr) {
        if (expr == null || expr.isBlank()) return false;
        try {
            parseDateTime(expr, LocalDateTime.of(2026, 1, 15, 12, 0, 0), LocalTime.MIDNIGHT);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isDynamicBoundExpression(String expr) {
        if (expr == null || expr.isBlank()) return false;
        String trimmed = expr.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return SpelExpressionEvaluator.looksLikeSpel(trimmed)
                || lower.startsWith("parent.")
                || lower.startsWith("fk.")
                || lower.startsWith("coalesce(");
    }

    public static boolean isValidDateExpressionOrRef(String expr) {
        if (expr == null || expr.isBlank()) return false;
        String trimmed = expr.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("coalesce(") && trimmed.endsWith(")")) {
            List<String> args = splitCoalesceArgs(trimmed);
            if (args.isEmpty()) return false;
            for (String arg : args) {
                if (!isValidDateExpressionOrRef(arg)) return false;
            }
            return true;
        }
        if (lower.startsWith("parent.")) {
            return trimmed.length() > "parent.".length();
        }
        if (lower.startsWith("fk.")) {
            String rest = trimmed.substring("fk.".length());
            int dot = rest.indexOf('.');
            return dot > 0 && dot < rest.length() - 1;
        }
        if (SpelExpressionEvaluator.looksLikeSpel(trimmed)) {
            return SpelExpressionEvaluator.SHARED.validateSyntax(trimmed).isEmpty();
        }
        return isValid(stripMatchingQuotes(trimmed));
    }

    public static List<String> splitCoalesceArgs(String expr) {
        if (expr == null) return List.of();
        String trimmed = expr.trim();
        if (!trimmed.toLowerCase(Locale.ROOT).startsWith("coalesce(") || !trimmed.endsWith(")")) {
            return List.of();
        }
        String inner = trimmed.substring("coalesce(".length(), trimmed.length() - 1);
        List<String> args = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                cur.append(c);
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                cur.append(c);
            } else if (!inSingle && !inDouble) {
                if (c == '(' || c == '[') {
                    depth++;
                    cur.append(c);
                } else if (c == ')' || c == ']') {
                    depth--;
                    cur.append(c);
                } else if (c == ',' && depth == 0) {
                    String s = cur.toString().trim();
                    if (!s.isEmpty()) args.add(s);
                    cur.setLength(0);
                } else {
                    cur.append(c);
                }
            } else {
                cur.append(c);
            }
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) args.add(tail);
        return args;
    }

    public static LocalDate evaluateDateExpression(
            String expr, Map<String, Object> row, ParentContext parentCtx, LocalDate refDate
    ) {
        if (expr == null || expr.isBlank()) return null;
        String trimmed = expr.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("coalesce(") && trimmed.endsWith(")")) {
            for (String arg : splitCoalesceArgs(trimmed)) {
                LocalDate resolved = evaluateDateExpression(arg, row, parentCtx, refDate);
                if (resolved != null) return resolved;
            }
            return null;
        }
        if (lower.startsWith("parent.") || lower.startsWith("fk.")) {
            Object raw = parentCtx != null ? parentCtx.resolvePath(trimmed) : null;
            return toLocalDate(raw, refDate);
        }
        if (SpelExpressionEvaluator.looksLikeSpel(trimmed)) {
            Object raw = SpelExpressionEvaluator.SHARED.evaluate(
                    trimmed, row != null ? row : Map.of(), parentCtx != null ? parentCtx : ParentContext.EMPTY);
            return toLocalDate(raw, refDate);
        }
        return parseDate(stripMatchingQuotes(trimmed), refDate);
    }

    public static LocalDateTime evaluateDateTimeExpression(
            String expr, Map<String, Object> row, ParentContext parentCtx, LocalDateTime refDateTime, LocalTime defaultTime
    ) {
        if (expr == null || expr.isBlank()) return null;
        String trimmed = expr.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("coalesce(") && trimmed.endsWith(")")) {
            for (String arg : splitCoalesceArgs(trimmed)) {
                LocalDateTime resolved = evaluateDateTimeExpression(arg, row, parentCtx, refDateTime, defaultTime);
                if (resolved != null) return resolved;
            }
            return null;
        }
        if (lower.startsWith("parent.") || lower.startsWith("fk.")) {
            Object raw = parentCtx != null ? parentCtx.resolvePath(trimmed) : null;
            return toLocalDateTime(raw, refDateTime, defaultTime);
        }
        if (SpelExpressionEvaluator.looksLikeSpel(trimmed)) {
            Object raw = SpelExpressionEvaluator.SHARED.evaluate(
                    trimmed, row != null ? row : Map.of(), parentCtx != null ? parentCtx : ParentContext.EMPTY);
            return toLocalDateTime(raw, refDateTime, defaultTime);
        }
        return parseDateTime(stripMatchingQuotes(trimmed), refDateTime, defaultTime);
    }

    private static String stripMatchingQuotes(String s) {
        if (s.length() >= 2 && ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\"")))) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static LocalDate toLocalDate(Object raw, LocalDate refDate) {
        if (raw == null) return null;
        if (raw instanceof LocalDate ld) return ld;
        if (raw instanceof LocalDateTime ldt) return ldt.toLocalDate();
        String s = raw.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return parseDate(s, refDate);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static LocalDateTime toLocalDateTime(Object raw, LocalDateTime refDateTime, LocalTime defaultTime) {
        if (raw == null) return null;
        if (raw instanceof LocalDateTime ldt) return ldt;
        if (raw instanceof LocalDate ld) return LocalDateTime.of(ld, defaultTime != null ? defaultTime : LocalTime.MIDNIGHT);
        String s = raw.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return parseDateTime(s, refDateTime, defaultTime);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static LocalDate applyDateOffsets(LocalDate base, String remainder, String original) {
        Matcher om = OFFSET_TERM.matcher(remainder);
        int pos = 0;
        LocalDate cur = base;
        while (pos < remainder.length()) {
            om.region(pos, remainder.length());
            if (!om.lookingAt()) {
                throw new IllegalArgumentException("Invalid date expression: '" + original + "'");
            }
            long sign = "-".equals(om.group(1)) ? -1L : 1L;
            long amount = Long.parseLong(om.group(2)) * sign;
            String unit = om.group(3) == null ? "d" : om.group(3).toLowerCase(Locale.ROOT);
            cur = switch (unit) {
                case "d", "day", "days" -> cur.plusDays(amount);
                case "w", "wk", "wks", "week", "weeks" -> cur.plusWeeks(amount);
                case "m", "mo", "mon", "mons", "month", "months" -> cur.plusMonths(amount);
                case "y", "yr", "yrs", "year", "years" -> cur.plusYears(amount);
                case "h", "hr", "hrs", "hour", "hours" -> cur.plusDays(amount / 24L);
                case "min", "mins", "minute", "minutes" -> cur.plusDays(amount / 1440L);
                default -> throw new IllegalArgumentException("Unsupported date unit '" + unit + "' in '" + original + "'");
            };
            pos = om.end();
        }
        return cur;
    }

    private static LocalDateTime applyDateTimeOffsets(LocalDateTime base, String remainder, String original) {
        Matcher om = OFFSET_TERM.matcher(remainder);
        int pos = 0;
        LocalDateTime cur = base;
        while (pos < remainder.length()) {
            om.region(pos, remainder.length());
            if (!om.lookingAt()) {
                throw new IllegalArgumentException("Invalid timestamp expression: '" + original + "'");
            }
            long sign = "-".equals(om.group(1)) ? -1L : 1L;
            long amount = Long.parseLong(om.group(2)) * sign;
            String unit = om.group(3) == null ? "d" : om.group(3).toLowerCase(Locale.ROOT);
            cur = switch (unit) {
                case "d", "day", "days" -> cur.plusDays(amount);
                case "w", "wk", "wks", "week", "weeks" -> cur.plusWeeks(amount);
                case "m", "mo", "mon", "mons", "month", "months" -> cur.plusMonths(amount);
                case "y", "yr", "yrs", "year", "years" -> cur.plusYears(amount);
                case "h", "hr", "hrs", "hour", "hours" -> cur.plusHours(amount);
                case "min", "mins", "minute", "minutes" -> cur.plusMinutes(amount);
                default -> throw new IllegalArgumentException("Unsupported timestamp unit '" + unit + "' in '" + original + "'");
            };
            pos = om.end();
        }
        return cur;
    }
}
