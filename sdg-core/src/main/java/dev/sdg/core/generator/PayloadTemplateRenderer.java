package dev.sdg.core.generator;

import dev.sdg.core.plugin.PayloadRenderer;
import dev.sdg.core.plugin.PluginRegistry;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders JSON/XML payload templates containing dynamic {@code {{token}}} placeholders and
 * {@code {{#repeat count=min..max [split=row.col|parent.col] [as=item] [scale=2] [minShare=0.01] [sep=,]}}...{{/repeat}}}
 * blocks backed by {@link SiblingSplitPlanner#partitionExact}.
 */
final class PayloadTemplateRenderer {

    private static final Pattern PAYLOAD_TOKEN = Pattern.compile("\\{\\{([^}]+)}}");
    private static final Pattern REPEAT_BLOCK = Pattern.compile(
            "\\{\\{#repeat\\s+([^}]+)}}(.*?)\\{\\{/repeat}}", Pattern.DOTALL);
    private static final Pattern ATTR_PAIR = Pattern.compile("(\\w+)\\s*=\\s*([^\\s]+)");

    private PayloadTemplateRenderer() {}

    static Object render(ValueGenerationContext ctx) {
        var rule = ctx.rule();
        String format = rule.getPayloadFormat();
        if (format != null && !format.isBlank()) {
            var customRenderer = PluginRegistry.findPayloadRenderer(format);
            if (customRenderer.isPresent()) {
                return renderWithPlugin(customRenderer.get(), ctx);
            }
        }
        String template = rule.getPayloadTemplate();
        if (template == null || template.isBlank()) {
            template = "XML".equalsIgnoreCase(format)
                    ? "<payload><id>{{int:1000,9999}}</id><status>{{enum:OK,WARN}}</status></payload>"
                    : "{\"id\":{{int:1000,9999}},\"status\":\"{{enum:OK,WARN}}\"}";
        }
        String afterRepeat = renderRepeatBlocks(template, ctx);
        String rendered = renderTokens(afterRepeat, ctx, null, null, 0);
        return DistributionSampler.fitLength(rendered, ctx.column());
    }

    private static Object renderWithPlugin(PayloadRenderer renderer, ValueGenerationContext ctx) {
        var rule = ctx.rule();
        Map<String, Object> rowValues = ctx.currentRow() != null ? ctx.currentRow() : Map.of();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("column", ctx.column().name());
        params.put("payloadFormat", rule.getPayloadFormat());
        params.put("seed", ctx.rng().nextLong());
        params.put("rowIndex", ctx.rowIndex());
        String rendered = renderer.render(rule.getPayloadTemplate(), rowValues, params);
        return DistributionSampler.fitLength(rendered, ctx.column());
    }

    private static String renderRepeatBlocks(String template, ValueGenerationContext ctx) {
        if (!template.contains("{{#repeat")) return template;
        Matcher m = REPEAT_BLOCK.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String body = m.group(2);
            String renderedBlock = evaluateRepeat(attrs, body, ctx);
            m.appendReplacement(out, Matcher.quoteReplacement(renderedBlock));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String evaluateRepeat(Map<String, String> attrs, String body, ValueGenerationContext ctx) {
        int[] bounds = parseCountBounds(attrs.getOrDefault("count", "1..3"));
        int count = (bounds[0] >= bounds[1]) ? bounds[0] : ctx.rng().nextInt(bounds[0], bounds[1] + 1);
        if (count <= 0) return "";

        String varName = attrs.getOrDefault("as", "item");
        int scale = parseIntOrDefault(attrs.get("scale"), 2);
        BigDecimal minShare = parseBdOrNull(attrs.get("minShare"));
        String sep = unquote(attrs.getOrDefault("sep", ","));

        List<BigDecimal> shares = null;
        String splitRef = attrs.get("split");
        if (splitRef != null && !splitRef.isBlank()) {
            BigDecimal total = resolveSplitTotal(splitRef, ctx);
            if (total != null) {
                shares = SiblingSplitPlanner.partitionExact(total, count, scale, minShare, ctx.rng());
            }
        }

        List<String> items = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            BigDecimal share = (shares != null && i < shares.size()) ? shares.get(i) : null;
            items.add(renderTokens(body, ctx, varName, share, i));
        }
        return String.join(sep, items);
    }

    private static String renderTokens(
            String text, ValueGenerationContext ctx, String itemVar, BigDecimal itemAmount, int itemIdx
    ) {
        Matcher m = PAYLOAD_TOKEN.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String token = m.group(1).trim();
            String replacement = evaluateToken(token, ctx, itemVar, itemAmount, itemIdx);
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String evaluateToken(
            String token, ValueGenerationContext ctx, String itemVar, BigDecimal itemAmount, int itemIdx
    ) {
        if (itemVar != null) {
            if (token.equals(itemVar + ".amount")) {
                return itemAmount != null ? itemAmount.toPlainString() : "0";
            }
            if (token.equals(itemVar + ".index")) {
                return Integer.toString(itemIdx);
            }
            if (token.equals(itemVar + ".seq")) {
                return Integer.toString(itemIdx + 1);
            }
        }
        var rng = ctx.rng();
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
            return DistributionSampler.DEFAULT_START_DATE.plusDays(rng.nextInt(2000)).toString();
        }
        if (token.toLowerCase(Locale.ROOT).startsWith("date:")) {
            return DynamicDateParser.parseDate(token.substring(5).trim(), ctx.referenceDateTime().toLocalDate()).toString();
        }
        if (token.startsWith("row.")) {
            Object val = ctx.lookupRowValue(token.substring(4));
            return val == null ? "" : val.toString();
        }
        if (token.startsWith("parent.") || token.startsWith("fk.")) {
            Object val = ctx.parentContext().resolvePath(token);
            return val == null ? "" : val.toString();
        }
        return token;
    }

    private static BigDecimal resolveSplitTotal(String ref, ValueGenerationContext ctx) {
        String trimmed = ref.trim();
        Object raw;
        if (trimmed.startsWith("row.")) {
            raw = ctx.lookupRowValue(trimmed.substring(4));
        } else if (trimmed.startsWith("parent.") || trimmed.startsWith("fk.")) {
            raw = ctx.parentContext().resolvePath(trimmed);
        } else {
            raw = trimmed;
        }
        if (raw == null) return null;
        if (raw instanceof BigDecimal bd) return bd;
        if (raw instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        return parseBdOrNull(raw.toString());
    }

    private static Map<String, String> parseAttrs(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        Matcher am = ATTR_PAIR.matcher(raw);
        while (am.find()) {
            map.put(am.group(1), am.group(2));
        }
        return map;
    }

    private static int[] parseCountBounds(String spec) {
        String s = unquote(spec);
        int dots = s.indexOf("..");
        if (dots > 0) {
            int lo = Math.max(0, parseIntOrDefault(s.substring(0, dots), 1));
            int hi = Math.max(lo, parseIntOrDefault(s.substring(dots + 2), lo));
            return new int[]{lo, hi};
        }
        int exact = Math.max(0, parseIntOrDefault(s, 1));
        return new int[]{exact, exact};
    }

    private static int parseIntOrDefault(String s, int def) {
        if (s == null || s.isBlank()) return def;
        try { return Integer.parseInt(unquote(s)); } catch (NumberFormatException ignored) { return def; }
    }

    private static BigDecimal parseBdOrNull(String s) {
        if (s == null || s.isBlank()) return null;
        try { return new BigDecimal(unquote(s)); } catch (NumberFormatException ignored) { return null; }
    }

    private static String unquote(String s) {
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("'") && t.endsWith("'")) || (t.startsWith("\"") && t.endsWith("\"")))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }
}
