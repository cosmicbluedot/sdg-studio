package dev.sdg.core.security;

import dev.sdg.core.api.PublicApi;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic binary SHA-256 Merkle tree digest over sorted shard artifact records and
 * RFC 8785 JSON Canonicalization Scheme (JCS) serializer for signed shard reduction manifests.
 */
@PublicApi
public final class MerkleTreeDigest {

    private static final HexFormat HEX = HexFormat.of();
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final String EMPTY_SHA256 = sha256Hex(new byte[0]);

    @PublicApi
    public record ArtifactDigest(String relativePath, String sha256, long byteSize) {
        public ArtifactDigest {
            if (relativePath == null || relativePath.isBlank()) {
                throw new IllegalArgumentException("relativePath must not be blank");
            }
            if (sha256 == null || !sha256.trim().matches("^[0-9a-fA-F]{64}$")) {
                throw new IllegalArgumentException("sha256 must be a 64-character hex digest");
            }
            if (byteSize < 0L) {
                throw new IllegalArgumentException("byteSize must be >= 0");
            }
            relativePath = normalizeRelativePath(relativePath);
            sha256 = sha256.trim().toLowerCase(Locale.ROOT);
        }
    }

    private MerkleTreeDigest() {}

    public static String computeMerkleRoot(List<ArtifactDigest> artifacts) {
        Objects.requireNonNull(artifacts, "artifacts must not be null");
        if (artifacts.isEmpty()) {
            return EMPTY_SHA256;
        }
        List<ArtifactDigest> sorted = new ArrayList<>(artifacts);
        sorted.sort(Comparator.comparing(ArtifactDigest::relativePath)
                .thenComparing(ArtifactDigest::sha256)
                .thenComparingLong(ArtifactDigest::byteSize));

        List<byte[]> level = new ArrayList<>(sorted.size());
        for (ArtifactDigest ad : sorted) {
            level.add(hashLeaf(ad));
        }

        while (level.size() > 1) {
            List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
            for (int i = 0; i < level.size(); i += 2) {
                if (i + 1 < level.size()) {
                    next.add(hashNode(level.get(i), level.get(i + 1)));
                } else {
                    next.add(level.get(i));
                }
            }
            level = next;
        }
        return HEX.formatHex(level.getFirst());
    }

    public static String sha256Hex(byte[] data) {
        Objects.requireNonNull(data, "data must not be null");
        return HEX.formatHex(newSha256().digest(data));
    }

    public static String sha256Hex(Path file) throws IOException {
        Objects.requireNonNull(file, "file must not be null");
        MessageDigest md = newSha256();
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return HEX.formatHex(md.digest());
    }

    public static String canonicalizeJson(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof JsonNode node) {
            return canonicalizeNode(node);
        }
        if (value instanceof String jsonText && looksLikeJsonDocument(jsonText)) {
            return canonicalizeNode(JSON_MAPPER.readTree(jsonText));
        }
        return canonicalizeNode(JSON_MAPPER.valueToTree(value));
    }

    public static String canonicalizeJsonString(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IllegalArgumentException("JSON text must not be blank");
        }
        return canonicalizeNode(JSON_MAPPER.readTree(rawJson));
    }

    private static String canonicalizeNode(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        writeCanonicalNode(node, sb);
        return sb.toString();
    }

    private static void writeCanonicalNode(JsonNode node, StringBuilder sb) {
        if (node == null || node.isNull()) {
            sb.append("null");
            return;
        }
        if (node.isBoolean()) {
            sb.append(node.booleanValue() ? "true" : "false");
            return;
        }
        if (node.isNumber()) {
            writeCanonicalNumber(node, sb);
            return;
        }
        if (node.isString()) {
            writeCanonicalString(node.asString(), sb);
            return;
        }
        if (node.isArray()) {
            sb.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) sb.append(',');
                writeCanonicalNode(node.get(i), sb);
            }
            sb.append(']');
            return;
        }
        if (node.isObject()) {
            List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                entries.add(e);
            }
            entries.sort(Map.Entry.comparingByKey());
            sb.append('{');
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) sb.append(',');
                Map.Entry<String, JsonNode> e = entries.get(i);
                writeCanonicalString(e.getKey(), sb);
                sb.append(':');
                writeCanonicalNode(e.getValue(), sb);
            }
            sb.append('}');
            return;
        }
        writeCanonicalString(node.asString(), sb);
    }

    private static void writeCanonicalNumber(JsonNode node, StringBuilder sb) {
        if (node.isIntegralNumber()) {
            sb.append(node.bigIntegerValue().toString());
            return;
        }
        double d = node.doubleValue();
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("RFC 8785 JCS forbids non-finite numbers");
        }
        if (d == 0.0) {
            sb.append('0');
            return;
        }
        BigDecimal bd = node.decimalValue();
        if (bd.scale() <= 0 || bd.stripTrailingZeros().scale() <= 0) {
            sb.append(bd.toBigIntegerExact().toString());
            return;
        }
        sb.append(Double.toString(d));
    }

    private static void writeCanonicalString(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static boolean looksLikeJsonDocument(String s) {
        String t = s.trim();
        return (t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"));
    }

    private static byte[] hashLeaf(ArtifactDigest ad) {
        MessageDigest md = newSha256();
        md.update((byte) 0x00);
        md.update(ad.relativePath().getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0x00);
        md.update(ad.sha256().getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0x00);
        md.update(Long.toString(ad.byteSize()).getBytes(StandardCharsets.UTF_8));
        return md.digest();
    }

    private static byte[] hashNode(byte[] left, byte[] right) {
        MessageDigest md = newSha256();
        md.update((byte) 0x01);
        md.update(left);
        md.update(right);
        return md.digest();
    }

    private static String normalizeRelativePath(String raw) {
        String norm = raw.trim().replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        while (norm.startsWith("/")) {
            norm = norm.substring(1);
        }
        if (norm.isEmpty()) {
            throw new IllegalArgumentException("relativePath must not normalize to empty");
        }
        return norm;
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
