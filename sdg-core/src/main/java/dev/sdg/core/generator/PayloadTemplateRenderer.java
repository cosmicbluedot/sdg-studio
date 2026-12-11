package dev.sdg.core.generator;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders JSON/XML payload templates containing dynamic {@code {{token}}} placeholders.
 */
final class PayloadTemplateRenderer {

    private static final Pattern PAYLOAD_TOKEN = Pattern.compile("\\{\\{([^}]+)}}");

    private PayloadTemplateRenderer() {}

    static Object render(ValueGenerationContext ctx) {
        var rule = ctx.rule();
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
            String replacement = evaluateToken(token, ctx);
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return DistributionSampler.fitLength(sb.toString(), ctx.column());
    }

    private static String evaluateToken(String token, ValueGenerationContext ctx) {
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
        return token;
    }
}
