package dev.sdg.server.api;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract guard ensuring the committed {@code sdg-ui/openapi/platform-openapi.json} spec used to
 * generate TypeScript API types never drifts from {@link PlatformOpenApiBuilder#buildSpec()}.
 *
 * <p>Run with {@code -Dsdg.openapi.update=true} to refresh the committed JSON snapshot after
 * updating {@link PlatformOpenApiBuilder}.
 */
class OpenApiSpecSyncTest {

    private static final JsonMapper CANONICAL_MAPPER = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    @Test
    void committedOpenApiSpecMatchesPlatformOpenApiBuilder() throws Exception {
        Path specPath = resolveSpecPath();
        Map<String, Object> liveSpec = PlatformOpenApiBuilder.buildSpec();

        if (Boolean.getBoolean("sdg.openapi.update")) {
            Files.createDirectories(specPath.getParent());
            String formatted = CANONICAL_MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(liveSpec) + "\n";
            Files.writeString(specPath, formatted);
        }

        assertThat(specPath)
                .as("Committed OpenAPI spec must exist at sdg-ui/openapi/platform-openapi.json")
                .exists();

        JsonNode expectedNode = CANONICAL_MAPPER.valueToTree(liveSpec);
        JsonNode committedNode = CANONICAL_MAPPER.readTree(Files.readString(specPath));

        assertThat(committedNode)
                .as("sdg-ui/openapi/platform-openapi.json drifted from PlatformOpenApiBuilder.buildSpec(). "
                        + "Refresh via -Dsdg.openapi.update=true and run 'npm run gen:api-types' in sdg-ui.")
                .isEqualTo(expectedNode);
    }

    private static Path resolveSpecPath() {
        Path fromModule = Path.of("..", "sdg-ui", "openapi", "platform-openapi.json").normalize();
        if (Files.exists(fromModule)) {
            return fromModule;
        }
        return Path.of("sdg-ui", "openapi", "platform-openapi.json").normalize();
    }
}
