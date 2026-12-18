package dev.sdg.core.config;

import java.util.Map;

/**
 * Structured configuration validation or rule-conflict diagnostic shared by the Web UI,
 * REST pre-flight checks, and {@code sdg-cli validate}.
 */
public record ValidationIssue(
        Severity severity,
        String code,
        String table,
        String column,
        String ruleType,
        String message,
        String precedenceNote,
        QuickFix quickFix
) {
    public enum Severity {
        /** Impossible or invalid configuration — blocks generation until fixed. */
        ERROR,
        /** Allowed — explains rule precedence or potential quality trade-off. */
        WARNING
    }

    /**
     * Explicit, deterministic 1-click remediation applied only when approved by the user
     * via {@link RuleConflictFixer}.
     */
    public record QuickFix(
            String action,
            String label,
            String description,
            Map<String, Object> params
    ) {
        public QuickFix {
            params = params == null ? Map.of() : Map.copyOf(params);
        }
    }

    public static ValidationIssue error(String code, String table, String column, String ruleType, String message) {
        return new ValidationIssue(Severity.ERROR, code, table, column, ruleType, message, null, null);
    }

    public static ValidationIssue error(
            String code, String table, String column, String ruleType, String message, QuickFix quickFix
    ) {
        return new ValidationIssue(Severity.ERROR, code, table, column, ruleType, message, null, quickFix);
    }

    public static ValidationIssue warning(
            String code, String table, String column, String ruleType, String message,
            String precedenceNote, QuickFix quickFix
    ) {
        return new ValidationIssue(Severity.WARNING, code, table, column, ruleType, message, precedenceNote, quickFix);
    }
}
