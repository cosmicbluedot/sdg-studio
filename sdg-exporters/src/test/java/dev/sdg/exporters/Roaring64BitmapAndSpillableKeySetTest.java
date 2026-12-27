package dev.sdg.exporters;

import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.exporters.subset.Roaring64Bitmap;
import dev.sdg.exporters.subset.SpillableKeySet;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Roaring64BitmapAndSpillableKeySetTest {

    @Test
    void roaring64HandlesUnsignedLowValuesBitsetPromotionAndSignedNegativeBigint() {
        Roaring64Bitmap bmp = new Roaring64Bitmap();
        assertThat(bmp.isEmpty()).isTrue();

        // Populate > 4096 values in one 16-bit container including unsigned char values >= 32768 and 65535
        for (int i = 0; i < 4_200; i++) {
            long key = 30_000L + i * 7L; // crosses 32768 signed short boundary cleanly
            assertThat(bmp.add(key)).isTrue();
        }
        assertThat(bmp.add(30_000L)).isFalse(); // duplicate rejected
        assertThat(bmp.add(65_535L)).isTrue();
        // Negative signed BIGINT values (-1L = 0xFFFF...FFFF, Long.MIN_VALUE = 0x8000...0000)
        assertThat(bmp.add(-1L)).isTrue();
        assertThat(bmp.add(-42L)).isTrue();
        assertThat(bmp.add(Long.MIN_VALUE)).isTrue();
        assertThat(bmp.add(0L)).isTrue();
        assertThat(bmp.add(Long.MAX_VALUE)).isTrue();

        assertThat(bmp.contains(30_000L + 4100 * 7L)).isTrue();
        assertThat(bmp.contains(65_535L)).isTrue();
        assertThat(bmp.contains(-1L)).isTrue();
        assertThat(bmp.contains(-42L)).isTrue();
        assertThat(bmp.contains(Long.MIN_VALUE)).isTrue();
        assertThat(bmp.contains(0L)).isTrue();
        assertThat(bmp.contains(Long.MAX_VALUE)).isTrue();
        assertThat(bmp.contains(99_999_999L)).isFalse();

        // Streamed iterator must yield unsigned ascending order without boxing
        List<Long> iterated = new ArrayList<>();
        var it = bmp.longIterator();
        while (it.hasNext()) {
            iterated.add(it.nextLong());
        }
        assertThat(iterated).hasSize(bmp.size());
        for (int i = 1; i < iterated.size(); i++) {
            assertThat(Long.compareUnsigned(iterated.get(i - 1), iterated.get(i))).isNegative();
        }
        // Negative -1L is unsigned-largest, after Long.MAX_VALUE
        assertThat(iterated.getFirst()).isEqualTo(0L);
        assertThat(iterated.getLast()).isEqualTo(-1L);

        bmp.clear();
        assertThat(bmp.isEmpty()).isTrue();
        assertThat(bmp.containerCount()).isZero();
    }

    @Test
    void spillableKeySetUsesRoaringForIntegralKeysAndSpillsTypedCompositeKeysToDiskWithCleanup() throws Exception {
        ColumnDef intPk = ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build();
        try (SpillableKeySet intSet = new SpillableKeySet(List.of(intPk), 10, false)) {
            assertThat(intSet.isUsingRoaring()).isTrue();
            for (int i = 1; i <= 50; i++) {
                assertThat(intSet.add(CompositeKey.ofSingle(i))).isTrue();
            }
            assertThat(intSet.addLong(999L)).isTrue();
            assertThat(intSet.containsLong(999L)).isTrue();
            assertThat(intSet.contains(CompositeKey.ofSingle(25))).isTrue();
            assertThat(intSet.spillFileCount()).isZero();
            assertThat(intSet.size()).isEqualTo(51);
        }

        // Composite + UUID + BigDecimal + LocalDate + LocalDateTime + >65KB String spill test
        String hugeStr = "X".repeat(70_000); // > 65535 bytes (would fail DataOutput.writeUTF)
        List<CompositeKey> expected = new ArrayList<>();
        List<Path> discoveredRunFiles = new ArrayList<>();
        Path tmpDir = Path.of(System.getProperty("java.io.tmpdir"));

        Set<Path> beforeRuns;
        try (var s = Files.list(tmpDir)) {
            beforeRuns = new HashSet<>(s.filter(p -> p.getFileName().toString().startsWith("sdg-subset-")).toList());
        }

        try (SpillableKeySet spillSet = new SpillableKeySet(List.of(
                ColumnDef.builder("K_UUID", LogicalType.UUID).build(),
                ColumnDef.builder("K_DEC", LogicalType.DECIMAL).build(),
                ColumnDef.builder("K_DATE", LogicalType.DATE).build(),
                ColumnDef.builder("K_STR", LogicalType.STRING).build()
        ), 10, false)) {
            assertThat(spillSet.isUsingRoaring()).isFalse();
            for (int i = 0; i < 45; i++) {
                CompositeKey k = CompositeKey.of(List.of(
                        new UUID(100L + i, 200L + i),
                        new BigDecimal("1234." + String.format("%02d", i)),
                        LocalDate.of(2026, 1, 1).plusDays(i),
                        LocalDateTime.of(2026, 1, 1, 10, 0).plusMinutes(i),
                        LocalTime.of(12, 0, i % 60),
                        i == 0 ? hugeStr : "key-" + i
                ));
                assertThat(spillSet.add(k)).isTrue();
                expected.add(k);
            }
            // Duplicate across spilled runs must not be re-added
            assertThat(spillSet.add(expected.get(0))).isFalse();
            assertThat(spillSet.add(expected.get(15))).isFalse();
            assertThat(spillSet.spillFileCount()).isGreaterThanOrEqualTo(3);
            assertThat(spillSet.sizeLong()).isEqualTo(45L);

            for (CompositeKey k : expected) {
                assertThat(spillSet.contains(k)).isTrue();
            }
            assertThat(spillSet.contains(CompositeKey.ofSingle("missing-key"))).isFalse();

            // Iterate merged sorted keys across runs + in-memory buffer
            Set<CompositeKey> iterated = new HashSet<>();
            for (CompositeKey k : spillSet) {
                iterated.add(k);
            }
            assertThat(iterated).hasSize(45).containsAll(expected);

            try (var s = Files.list(tmpDir)) {
                s.filter(p -> p.getFileName().toString().startsWith("sdg-subset-"))
                        .filter(p -> !beforeRuns.contains(p))
                        .forEach(discoveredRunFiles::add);
            }
            assertThat(discoveredRunFiles).isNotEmpty();
        }

        // close() must delete all temporary .run files
        for (Path p : discoveredRunFiles) {
            assertThat(Files.exists(p)).isFalse();
        }

        SpillableKeySet closedSet = new SpillableKeySet(5);
        closedSet.close();
        assertThatThrownBy(() -> closedSet.add(CompositeKey.ofSingle(1)))
                .isInstanceOf(IllegalStateException.class);
    }
}
