package dev.sdg.core.config;

/**
 * Supported typed column value generators configurable via Mantine UI or {@code sdg-project.yaml}.
 */
public enum GeneratorType {
    /** Auto-inferred from SQL type, length, CHECK constraints, or column name. */
    AUTO,
    /** Mask pattern: '#' = digit, '?' = uppercase letter, 'a' = lowercase letter, '*' = alphanumeric. */
    PATTERN,
    /** Regular expression generator (e.g. {@code [1-9][0-9]{8}}). */
    REGEX,
    /** Formatted deterministic sequence (e.g. {@code %09d} starting at {@code 100000001}). */
    SEQUENCE,
    /** Bounded string with explicit min/max length and character set. */
    STRING,
    /** Weighted enum / code set (e.g. ACT 75%, PEN 15%, CLS 10%). */
    CODE_SET,
    /** Numeric or date/timestamp range. */
    RANGE,
    /** Date or timestamp offset relative to another column in the same row. */
    RELATIVE_DATE,
    /** Legacy mainframe/DB2 date encoded as a formatted integer (e.g. 20261209) or fixed string. */
    LEGACY_DATE,
    /** Structured JSON or XML text payload rendered from a lightweight template. */
    PAYLOAD,
    /** Semantic Datafaker provider (e.g. {@code name.firstName}, {@code internet.emailAddress}). */
    FAKER,
    /** Conditional IF/ELSE-IF/ELSE rule evaluated via sandboxed SpEL against already-generated columns. */
    CONDITIONAL,
    /** Weighted mixture of 2+ sub-generators (e.g. 85% normal range + 15% high-value outliers). */
    WEIGHTED_MIX,
    /** Computed formula evaluated via sandboxed SpEL (e.g. {@code #row['quantity'] * #row['unit_price']}). */
    COMPUTED,
    /** Progressive marginal tax/fee/commission bracket calculator over a numeric input column. */
    TIERED_BRACKET,
    /** Plugin-provided custom deterministic column generator ({@code CustomRuleProvider}). */
    CUSTOM,
    /** Fixed constant value. */
    CONSTANT
}
