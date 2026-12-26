package dev.sdg.core.packs;

import dev.sdg.core.api.PublicApi;
import org.snakeyaml.engine.v2.api.LoadSettings;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Loads and caches the built-in {@link DomainPack} catalog from classpath YAML resources.
 */
@PublicApi
public final class DomainPackRegistry {

    private static final YAMLMapper YAML_MAPPER = YAMLMapper.builder(YAMLFactory.builder()
            .loadSettings(LoadSettings.builder().setCodePointLimit(4 * 1024 * 1024).build()).build()).build();

    private static final List<DomainPack> PACKS = loadAllPacks();
    private static final Map<DomainPackId, DomainPack> BY_ID = indexById(PACKS);

    private DomainPackRegistry() {}

    public static List<DomainPack> listAll() {
        return Collections.unmodifiableList(new ArrayList<>(PACKS));
    }

    public static Optional<DomainPack> find(String idOrSlug) {
        return DomainPackId.fromString(idOrSlug).map(BY_ID::get);
    }

    public static DomainPack getRequired(String idOrSlug) {
        return find(idOrSlug).orElseThrow(() -> new IllegalArgumentException(
                "Unknown domain pack '" + idOrSlug + "'. Valid packs: " + Arrays.toString(DomainPackId.values())));
    }

    public static DomainPack get(DomainPackId id) {
        Objects.requireNonNull(id, "id must not be null");
        DomainPack pack = BY_ID.get(id);
        if (pack == null) {
            throw new IllegalStateException("Missing pack resource: " + id.resourcePath());
        }
        return pack;
    }

    private static List<DomainPack> loadAllPacks() {
        List<DomainPack> loaded = new ArrayList<>(DomainPackId.values().length);
        for (DomainPackId id : DomainPackId.values()) {
            String path = id.resourcePath();
            try (InputStream in = DomainPackRegistry.class.getResourceAsStream(path)) {
                if (in == null) {
                    throw new IllegalStateException("Built-in domain pack resource not found on classpath: " + path);
                }
                String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                DomainPack pack = YAML_MAPPER.readValue(yaml, DomainPack.class);
                if (pack.getId() == null || pack.getId().isBlank()) {
                    pack.setId(id.name());
                }
                if (pack.getName() == null || pack.getName().isBlank()) {
                    pack.setName(id.defaultTitle());
                }
                if (pack.getDomain() == null || pack.getDomain().isBlank()) {
                    pack.setDomain(id.defaultDomain());
                }
                loaded.add(pack);
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to load domain pack from " + path, ex);
            }
        }
        return List.copyOf(loaded);
    }

    private static Map<DomainPackId, DomainPack> indexById(List<DomainPack> packs) {
        Map<DomainPackId, DomainPack> map = new EnumMap<>(DomainPackId.class);
        for (int i = 0; i < packs.size(); i++) {
            map.put(DomainPackId.values()[i], packs.get(i));
        }
        return Collections.unmodifiableMap(map);
    }
}
