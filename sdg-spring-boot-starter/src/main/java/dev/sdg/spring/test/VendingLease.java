package dev.sdg.spring.test;

import java.util.List;
import java.util.Map;

/**
 * Active TTL-leased dataset checked out by {@link SdgVend} and injected into a JUnit 5 test method.
 */
public record VendingLease(
        String leaseId,
        String project,
        String scenarioSlug,
        long seed,
        boolean servedFromPool,
        Map<String, List<Map<String, Object>>> tables,
        Map<String, Integer> rowCounts,
        String formattedText
) {}
