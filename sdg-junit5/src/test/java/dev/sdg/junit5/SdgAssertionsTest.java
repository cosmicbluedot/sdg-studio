package dev.sdg.junit5;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SdgAssertionsTest {

    private static SchemaModel buildSchema() {
        TableId usersId = new TableId(null, "public", "users");
        TableId ordersId = new TableId(null, "public", "orders");
        TableDef users = new TableDef(
                usersId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).rawSqlType("INT").nullable(false).build(),
                        ColumnDef.builder("status", LogicalType.STRING).rawSqlType("VARCHAR(20)").nullable(true).build()
                ),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );
        TableDef orders = new TableDef(
                ordersId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).rawSqlType("INT").nullable(false).build(),
                        ColumnDef.builder("user_id", LogicalType.INTEGER).rawSqlType("INT").nullable(true).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).rawSqlType("DECIMAL(10,2)").nullable(false).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("fk_orders_user", ordersId, List.of("user_id"), usersId, List.of("id"), false)),
                List.of()
        );
        return new SchemaModel(DialectType.POSTGRESQL, List.of(users, orders));
    }

    private static SdgSliceData sliceWith(Map<String, List<Map<String, Object>>> tables, Map<String, Integer> counts) {
        return new SdgSliceData(
                "local-1",
                "demo",
                "",
                1L,
                true,
                "JSON",
                true,
                false,
                Map.of(),
                tables,
                counts,
                null,
                Map.of()
        );
    }

    @Test
    void assertionPassPathsIncludingNumericNormalizationAndNullableFk() {
        SchemaModel schema = buildSchema();
        Map<String, Object> rowWithNullFk = new LinkedHashMap<>();
        rowWithNullFk.put("id", 2);
        rowWithNullFk.put("user_id", null);
        rowWithNullFk.put("amount", new BigDecimal("25.00"));

        SdgSliceData slice = sliceWith(
                Map.of(
                        "public.users", List.of(Map.of("id", 1L, "status", "ACTIVE")),
                        "public.orders", List.of(
                                Map.of("id", 1, "user_id", 1, "amount", new BigDecimal("10.50")),
                                rowWithNullFk
                        )
                ),
                Map.of("public.users", 1, "public.orders", 2)
        );

        SdgAssertions.assertRowCount(slice, "users", 1);
        SdgAssertions.assertRowCount(slice, "ORDERS", 2);
        SdgAssertions.assertNoNulls(slice, "users", "id", "status");
        SdgAssertions.assertColumnValues(slice, "users", "status", List.of("ACTIVE", "PENDING"));
        SdgAssertions.assertColumnValues(
                new VendingLease("local-1", "demo", "", 1L, false, "JSON", true, false,
                        Map.of(), slice.tables(), slice.rowCounts(), null, Map.of()),
                "users",
                "status",
                List.of("ACTIVE", "PENDING")
        );
        SdgAssertions.assertColumnValues(slice, "orders", "amount", List.of(new BigDecimal("10.5"), new BigDecimal("25")));
        SdgAssertions.assertAllForeignKeysValid(slice, schema);
        SdgAssertions.assertAllForeignKeysValid(
                sliceWith(Map.of("public.users", List.of(Map.of("id", 1))), Map.of()),
                schema
        );
        assertThat(slice.rowCount("missing_table")).isZero();
        assertThat(slice.columnNames("missing_table")).isEmpty();
        assertThat(slice.table("missing_table")).isEmpty();
    }

    @Test
    void assertionFailurePathsProduceClearAssertionErrors() {
        SchemaModel schema = buildSchema();
        Map<String, Object> badNullRow = new LinkedHashMap<>();
        badNullRow.put("id", 1);
        badNullRow.put("status", null);

        SdgSliceData badSlice = sliceWith(
                Map.of(
                        "users", List.of(badNullRow),
                        "orders", List.of(Map.of("id", 10, "user_id", 999, "amount", -5))
                ),
                Map.of("users", 1, "orders", 1)
        );

        assertThatThrownBy(() -> SdgAssertions.assertRowCount(badSlice, "users", 3))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Expected table 'users' to have 3 rows, but found 1");

        assertThatThrownBy(() -> SdgAssertions.assertNoNulls(badSlice, "users", "status"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Null value found in table 'users' column 'status'");

        assertThatThrownBy(() -> SdgAssertions.assertNoNulls(badSlice, "users"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> SdgAssertions.assertColumnValues(badSlice, "orders", "amount", v -> ((Number) v).intValue() > 0))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Predicate failed");

        assertThatThrownBy(() -> SdgAssertions.assertColumnValues(badSlice, "orders", "amount", List.of(10, 20)))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Predicate failed");

        assertThatThrownBy(() -> SdgAssertions.assertAllForeignKeysValid(badSlice, schema))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("fk_orders_user")
                .hasMessageContaining("999");
    }
}
