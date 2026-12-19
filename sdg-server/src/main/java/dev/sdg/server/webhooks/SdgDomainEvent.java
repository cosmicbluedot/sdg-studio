package dev.sdg.server.webhooks;

import java.util.Map;

/**
 * Spring application event emitted by core server services for outbound webhook dispatch.
 */
public record SdgDomainEvent(
        String eventType,
        String projectName,
        Map<String, Object> payload
) {}
