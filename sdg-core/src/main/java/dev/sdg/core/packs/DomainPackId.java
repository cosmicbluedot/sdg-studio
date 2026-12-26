package dev.sdg.core.packs;

import dev.sdg.core.api.PublicApi;

import java.util.Locale;
import java.util.Optional;

/**
 * Canonical identifiers for the built-in composable domain YAML packs shipped in {@code sdg-core}.
 */
@PublicApi
public enum DomainPackId {

    BANKING_LEDGER("banking-ledger", "Banking & Multi-Currency Ledger", "Finance"),
    HEALTHCARE_CLAIMS("healthcare-claims", "Healthcare Claims & Adjudication", "Healthcare"),
    INSURANCE_POLICY("insurance-policy", "Insurance Policies & Heavy-Tail Claims", "Insurance"),
    RETAIL_INVENTORY("retail-inventory", "Retail Orders, FX Payments & Fulfillment", "Retail"),
    TELCO_CDR("telco-cdr", "Telecom CDRs, Usage Slabs & Holidays", "Telecommunications");

    private final String slug;
    private final String defaultTitle;
    private final String defaultDomain;

    DomainPackId(String slug, String defaultTitle, String defaultDomain) {
        this.slug = slug;
        this.defaultTitle = defaultTitle;
        this.defaultDomain = defaultDomain;
    }

    public String slug() {
        return slug;
    }

    public String defaultTitle() {
        return defaultTitle;
    }

    public String defaultDomain() {
        return defaultDomain;
    }

    public String resourcePath() {
        return "/packs/" + slug + ".yaml";
    }

    public static Optional<DomainPackId> fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        for (DomainPackId id : values()) {
            if (id.slug.equals(norm) || id.name().equalsIgnoreCase(raw.trim())) {
                return Optional.of(id);
            }
        }
        return Optional.empty();
    }
}
