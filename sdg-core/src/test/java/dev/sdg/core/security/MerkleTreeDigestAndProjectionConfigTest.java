package dev.sdg.core.security;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TargetProjectionConfig;
import dev.sdg.core.security.MerkleTreeDigest.ArtifactDigest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MerkleTreeDigestAndProjectionConfigTest {

    @Test
    void computesDeterministicBinaryMerkleRootAndValidatesArtifacts(@TempDir Path tempDir) throws Exception {
        String emptyRoot = MerkleTreeDigest.computeMerkleRoot(List.of());
        assertThat(emptyRoot).isEqualTo(MerkleTreeDigest.sha256Hex(new byte[0]));

        Path f1 = tempDir.resolve("a.parquet");
        Path f2 = tempDir.resolve("b.parquet");
        Files.writeString(f1, "shard-0-payload", StandardCharsets.UTF_8);
        Files.writeString(f2, "shard-1-payload", StandardCharsets.UTF_8);

        ArtifactDigest d1 = new ArtifactDigest("./sub\\a.parquet", MerkleTreeDigest.sha256Hex(f1), Files.size(f1));
        ArtifactDigest d2 = new ArtifactDigest("/b.parquet", MerkleTreeDigest.sha256Hex(f2), Files.size(f2));
        ArtifactDigest d3 = new ArtifactDigest("c.json", MerkleTreeDigest.sha256Hex("meta".getBytes(StandardCharsets.UTF_8)), 4L);

        assertThat(d1.relativePath()).isEqualTo("sub/a.parquet");
        assertThat(d2.relativePath()).isEqualTo("b.parquet");

        // Order-independent (sorted internally) for odd and even counts
        assertThat(MerkleTreeDigest.computeMerkleRoot(List.of(d1))).hasSize(64);
        String rootA = MerkleTreeDigest.computeMerkleRoot(List.of(d3, d1, d2));
        String rootB = MerkleTreeDigest.computeMerkleRoot(List.of(d1, d2, d3));
        assertThat(rootA).isEqualTo(rootB).hasSize(64);

        // Tampering any field changes root
        ArtifactDigest tamperedSize = new ArtifactDigest(d1.relativePath(), d1.sha256(), d1.byteSize() + 1L);
        assertThat(MerkleTreeDigest.computeMerkleRoot(List.of(tamperedSize, d2, d3))).isNotEqualTo(rootA);

        assertThatThrownBy(() -> new ArtifactDigest(" ", d1.sha256(), 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactDigest("a.parquet", "not-hex", 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactDigest("a.parquet", d1.sha256(), -1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactDigest("/", d1.sha256(), 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void canonicalizesJsonPerRfc8785Jcs() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("z", 1);
        a.put("a", List.of(true, false, -0.0, 12.5, "hi\n\"\\u\u0001\b\f\r\t"));
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("k2", 2.0);
        nested.put("k1", null);
        a.put("m", nested);

        String c1 = MerkleTreeDigest.canonicalizeJson(a);
        String c2 = MerkleTreeDigest.canonicalizeJsonString(
                "{\"m\": {\"k1\": null, \"k2\": 2.0}, \"a\": [true, false, -0.0, 12.5, \"hi\\n\\\"\\\\u\\u0001\\b\\f\\r\\t\"], \"z\": 1}");
        assertThat(c1).isEqualTo(c2);
        assertThat(c1).isEqualTo("{\"a\":[true,false,0,12.5,\"hi\\n\\\"\\\\u\\u0001\\b\\f\\r\\t\"],\"m\":{\"k1\":null,\"k2\":2},\"z\":1}");
        assertThat(MerkleTreeDigest.canonicalizeJson("{\"b\":1,\"a\":2}")).isEqualTo("{\"a\":2,\"b\":1}");
        assertThat(MerkleTreeDigest.canonicalizeJson("plain")).isEqualTo("\"plain\"");
        assertThat(MerkleTreeDigest.canonicalizeJson(null)).isEqualTo("null");
        assertThatThrownBy(() -> MerkleTreeDigest.canonicalizeJsonString(" "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MerkleTreeDigest.canonicalizeJson(Map.of("bad", Double.NaN)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void targetProjectionConfigRoundTripsInProjectConfigYaml() {
        TargetProjectionConfig proj = new TargetProjectionConfig();
        proj.setType(null);
        assertThat(proj.getType()).isEqualTo(TargetProjectionConfig.ProjectionType.DOCUMENT_NDJSON);
        proj.setEmbedChildren(null);
        assertThat(proj.getEmbedChildren()).isEmpty();
        proj.setId("orders-doc");
        proj.setType(TargetProjectionConfig.ProjectionType.ELASTICSEARCH_BULK);
        proj.setRootTable("public.orders");
        proj.setEmbedChildren(List.of("public.order_items"));
        proj.setMaxEmbeddedChildren(50);
        proj.setTopicPrefix("sdg.cdc");
        proj.setIndexPrefix("sdg-idx");
        proj.setEmitDeleteEvents(true);
        proj.setDeleteEventRate(0.10);
        proj.setEmitSchemaEnvelope(true);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("proj-test");
        cfg.setTargetProjections(null);
        assertThat(cfg.getTargetProjections()).isEmpty();
        cfg.setTargetProjections(List.of(proj));

        ProjectConfigLoader loader = new ProjectConfigLoader();
        String yaml = loader.toYaml(cfg);
        ProjectConfig loaded = loader.parseYaml(yaml);
        assertThat(loaded.getTargetProjections()).hasSize(1);
        TargetProjectionConfig out = loaded.getTargetProjections().getFirst();
        assertThat(out.getId()).isEqualTo("orders-doc");
        assertThat(out.getType()).isEqualTo(TargetProjectionConfig.ProjectionType.ELASTICSEARCH_BULK);
        assertThat(out.getRootTable()).isEqualTo("public.orders");
        assertThat(out.getEmbedChildren()).containsExactly("public.order_items");
        assertThat(out.getMaxEmbeddedChildren()).isEqualTo(50);
        assertThat(out.isEmitDeleteEvents()).isTrue();
        assertThat(out.getDeleteEventRate()).isEqualTo(0.10);
        assertThat(out.isEmitSchemaEnvelope()).isTrue();
    }
}
