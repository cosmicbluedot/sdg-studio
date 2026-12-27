package dev.sdg.cli.cmd;

import dev.sdg.core.security.JdbcSecurityValidator;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redacts credentials, tokens, private keys, URL userinfo, and dynamic secret references
 * before diagnostic support bundles are written to disk or returned from admin APIs.
 */
public final class SupportBundleScrubber {

    private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern URL_USERINFO = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.-]*://[^/@\\s'\"]*:)[^@\\s'\"]+(@)");
    private static final Pattern AUTH_HEADER = Pattern.compile(
            "(?i)(Authorization\\s*:\\s*(?:Bearer|Basic)\\s+)[^\\s,;'\"]+");
    private static final Pattern SDG_API_KEY_HEADER = Pattern.compile(
            "(?i)(X-SDG-API-Key\\s*:\\s*)[^\\s,;'\"]+");
    private static final Pattern VAULT_TOKEN_HEADER = Pattern.compile(
            "(?i)(X-Vault-Token\\s*:\\s*)[^\\s,;'\"]+");
    private static final Pattern SDG_PAT_TOKEN = Pattern.compile(
            "\\bsdg_pat_[A-Za-z0-9._-]+");
    private static final Pattern AWS_KEY_ID = Pattern.compile(
            "(?<![A-Z0-9])(AKIA|ASIA)[0-9A-Z]{16}(?![A-Z0-9])");
    private static final Pattern DYNAMIC_SECRET_REF = Pattern.compile(
            "(?i)\\b(rds-iam:|vault-db:|vault:|aws-sm:)[^\\s,;'\")\\]}]+");
    private static final Pattern SENSITIVE_KV = Pattern.compile(
            "(?i)(\"?[A-Za-z0-9_.-]{0,64}(?:password|passwd|pwd|secret|token|private[_-]?key|api[_-]?key|signing[_-]?key|encryption[_-]?key|key[_-]?material|access[_-]?key|master[_-]?key|auth[_-]?key|credential|x-amz-signature)[A-Za-z0-9_.-]{0,64}\"?\\s*[:=]\\s*)(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;}\\]\\r\\n]+)");
    private static final Pattern YAML_BLOCK_HEADER = Pattern.compile(
            "^([ \\t]*)([^:#\\r\\n]+?)[ \\t]*:[ \\t]*([|>][+-]?)[ \\t]*(?:#.*)?$");

    private SupportBundleScrubber() {}

    public static String scrub(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String out = scrubYamlBlockScalars(input);
        out = PEM_PRIVATE_KEY.matcher(out).replaceAll(
                "-----BEGIN PRIVATE KEY-----\n***REDACTED***\n-----END PRIVATE KEY-----");
        out = JdbcSecurityValidator.sanitizeErrorMessage(out);
        out = URL_USERINFO.matcher(out).replaceAll("$1***$2");
        out = AUTH_HEADER.matcher(out).replaceAll("$1***");
        out = SDG_API_KEY_HEADER.matcher(out).replaceAll("$1***");
        out = VAULT_TOKEN_HEADER.matcher(out).replaceAll("$1***");
        out = SDG_PAT_TOKEN.matcher(out).replaceAll("sdg_pat_***");
        out = AWS_KEY_ID.matcher(out).replaceAll("$1****************");
        out = DYNAMIC_SECRET_REF.matcher(out).replaceAll("$1***");
        out = scrubSensitiveKeyValues(out);
        return out;
    }

    private static String scrubSensitiveKeyValues(String input) {
        Matcher m = SENSITIVE_KV.matcher(input);
        StringBuilder sb = new StringBuilder(input.length());
        while (m.find()) {
            String prefix = m.group(1);
            String val = m.group(2);
            String replacement;
            if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
                replacement = "\"***\"";
            } else if (val.startsWith("'") && val.endsWith("'") && val.length() >= 2) {
                replacement = "'***'";
            } else {
                replacement = "***";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(prefix + replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String scrubYamlBlockScalars(String input) {
        String[] lines = input.split("\r?\n", -1);
        StringBuilder out = new StringBuilder(input.length());
        int skippingBaseIndent = -1;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (skippingBaseIndent >= 0) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                int indent = leadingSpaces(line);
                if (indent > skippingBaseIndent) {
                    continue;
                }
                skippingBaseIndent = -1;
            }
            Matcher m = YAML_BLOCK_HEADER.matcher(line);
            if (m.matches() && isSensitiveKey(m.group(2))) {
                String indentStr = m.group(1);
                String key = m.group(2);
                skippingBaseIndent = leadingSpaces(indentStr);
                if (i > 0) out.append('\n');
                out.append(indentStr).append(key).append(": ***REDACTED***");
                continue;
            }
            if (i > 0) out.append('\n');
            out.append(line);
        }
        return out.toString();
    }

    private static int leadingSpaces(String s) {
        int n = 0;
        while (n < s.length() && (s.charAt(n) == ' ' || s.charAt(n) == '\t')) {
            n++;
        }
        return n;
    }

    private static final java.util.List<String> SENSITIVE_KEY_STEMS = java.util.List.of(
            "password", "passwd", "secret", "token", "privatekey", "private_key", "private-key",
            "apikey", "api_key", "api-key", "signingkey", "signing_key", "signing-key",
            "encryptionkey", "encryption_key", "encryption-key", "accesskey", "access_key", "access-key",
            "masterkey", "master_key", "master-key", "authkey", "auth_key", "auth-key",
            "credential", "pem", "keymaterial", "key_material", "key-material");

    private static boolean isSensitiveKey(String rawKey) {
        String k = rawKey.trim().replace("\"", "").replace("'", "").toLowerCase(Locale.ROOT);
        if ("pwd".equals(k)) {
            return true;
        }
        for (String stem : SENSITIVE_KEY_STEMS) {
            if (k.contains(stem)) {
                return true;
            }
        }
        return false;
    }
}
