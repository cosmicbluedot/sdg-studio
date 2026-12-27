package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;

import java.util.List;
import java.util.Objects;

/**
 * Capability descriptors for a {@link DatabaseDialect}, replacing hardcoded dialect enum switches
 * across schema introspection, DDL generation, and bulk loading.
 */
@PublicApi
public record DialectCapabilities(
        boolean supportsSchemas,
        boolean supportsCatalogs,
        boolean catalogIsSchema,
        boolean uppercaseCatalog,
        String identifierQuoteOpen,
        String identifierQuoteClose,
        boolean supportsNativeArrays,
        boolean supportsStruct,
        boolean supportsJsonb,
        boolean supportsVector,
        boolean supportsCheckConstraints,
        boolean supportsForeignKeys,
        boolean supportsIdentity,
        List<String> jdbcUrlPrefixes,
        String displayName
) {
    private static final DialectCapabilities DEFAULTS = builder().build();

    public DialectCapabilities {
        identifierQuoteOpen = (identifierQuoteOpen == null || identifierQuoteOpen.isEmpty()) ? "\"" : identifierQuoteOpen;
        identifierQuoteClose = (identifierQuoteClose == null || identifierQuoteClose.isEmpty()) ? "\"" : identifierQuoteClose;
        jdbcUrlPrefixes = jdbcUrlPrefixes == null ? List.of() : List.copyOf(jdbcUrlPrefixes);
        displayName = (displayName == null || displayName.isBlank()) ? "Generic SQL" : displayName;
    }

    public static DialectCapabilities defaults() {
        return DEFAULTS;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean supportsSchemas = true;
        private boolean supportsCatalogs = true;
        private boolean catalogIsSchema = false;
        private boolean uppercaseCatalog = false;
        private String identifierQuoteOpen = "\"";
        private String identifierQuoteClose = "\"";
        private boolean supportsNativeArrays = false;
        private boolean supportsStruct = false;
        private boolean supportsJsonb = false;
        private boolean supportsVector = false;
        private boolean supportsCheckConstraints = true;
        private boolean supportsForeignKeys = true;
        private boolean supportsIdentity = true;
        private List<String> jdbcUrlPrefixes = List.of();
        private String displayName = "Generic SQL";

        private Builder() {}

        public Builder supportsSchemas(boolean v) { this.supportsSchemas = v; return this; }
        public Builder supportsCatalogs(boolean v) { this.supportsCatalogs = v; return this; }
        public Builder catalogIsSchema(boolean v) { this.catalogIsSchema = v; return this; }
        public Builder uppercaseCatalog(boolean v) { this.uppercaseCatalog = v; return this; }
        public Builder identifierQuotes(String open, String close) {
            this.identifierQuoteOpen = Objects.requireNonNull(open);
            this.identifierQuoteClose = Objects.requireNonNull(close);
            return this;
        }
        public Builder supportsNativeArrays(boolean v) { this.supportsNativeArrays = v; return this; }
        public Builder supportsStruct(boolean v) { this.supportsStruct = v; return this; }
        public Builder supportsJsonb(boolean v) { this.supportsJsonb = v; return this; }
        public Builder supportsVector(boolean v) { this.supportsVector = v; return this; }
        public Builder supportsCheckConstraints(boolean v) { this.supportsCheckConstraints = v; return this; }
        public Builder supportsForeignKeys(boolean v) { this.supportsForeignKeys = v; return this; }
        public Builder supportsIdentity(boolean v) { this.supportsIdentity = v; return this; }
        public Builder jdbcUrlPrefixes(List<String> prefixes) {
            this.jdbcUrlPrefixes = prefixes == null ? List.of() : List.copyOf(prefixes);
            return this;
        }
        public Builder displayName(String displayName) { this.displayName = displayName; return this; }

        public DialectCapabilities build() {
            return new DialectCapabilities(
                    supportsSchemas, supportsCatalogs, catalogIsSchema, uppercaseCatalog,
                    identifierQuoteOpen, identifierQuoteClose,
                    supportsNativeArrays, supportsStruct, supportsJsonb, supportsVector,
                    supportsCheckConstraints, supportsForeignKeys, supportsIdentity,
                    jdbcUrlPrefixes, displayName
            );
        }
    }
}
