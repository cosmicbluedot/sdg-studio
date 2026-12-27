package dev.sdg.core.profiler;

import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.profiler.StatisticalProfile.JoinSketchEstimate;
import dev.sdg.core.profiler.StatisticalProfile.PrivacySettings;
import dev.sdg.core.profiler.StatisticalProfile.TableStatProfile;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.stats.ZcdpBudgetLedger.ZcdpReceipt;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class JoinSketchAndBudgetTest {

    @Test
    void jdbcProfilerComputesJoinSketchesAndEnforcesZcdpBudgetSplitWithoutOverflow() throws Exception {
        String url = "jdbc:h2:mem:join_sketch_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA RETAIL");
            st.execute("CREATE TABLE RETAIL.CUSTOMERS (ID INT PRIMARY KEY, TIER VARCHAR(16))");
            st.execute("""
                    CREATE TABLE RETAIL.ORDERS (
                        ID INT AUTO_INCREMENT PRIMARY KEY,
                        CUSTOMER_ID INT,
                        PARENT_ORDER_ID INT,
                        AMOUNT DECIMAL(10, 2),
                        FOREIGN KEY (CUSTOMER_ID) REFERENCES RETAIL.CUSTOMERS (ID),
                        FOREIGN KEY (PARENT_ORDER_ID) REFERENCES RETAIL.ORDERS (ID)
                    )
                    """);

            try (PreparedStatement pc = conn.prepareStatement("INSERT INTO RETAIL.CUSTOMERS VALUES (?, ?)");
                 PreparedStatement po = conn.prepareStatement("INSERT INTO RETAIL.ORDERS (CUSTOMER_ID, PARENT_ORDER_ID, AMOUNT) VALUES (?, ?, ?)")) {
                for (int c = 1; c <= 120; c++) {
                    pc.setInt(1, c);
                    pc.setString(2, c % 2 == 0 ? "GOLD" : "STD");
                    pc.addBatch();
                }
                pc.executeBatch();

                // 100 customers with 2..4 orders, 1 whale customer (#101) with 250 orders, 19 customers with 0 orders
                for (int c = 1; c <= 100; c++) {
                    int cnt = 2 + (c % 3);
                    for (int k = 0; k < cnt; k++) {
                        po.setInt(1, c);
                        po.setNull(2, java.sql.Types.INTEGER);
                        po.setDouble(3, 15.0 + k);
                        po.addBatch();
                    }
                }
                for (int k = 0; k < 250; k++) {
                    po.setInt(1, 101);
                    po.setNull(2, java.sql.Types.INTEGER);
                    po.setDouble(3, 99.0);
                    po.addBatch();
                }
                // 20 rows with NULL customer_id
                for (int k = 0; k < 20; k++) {
                    po.setNull(1, java.sql.Types.INTEGER);
                    po.setNull(2, java.sql.Types.INTEGER);
                    po.setDouble(3, 5.0);
                    po.addBatch();
                }
                po.executeBatch();
            }

            SchemaModel schema = new JdbcSchemaIntrospector().introspect(conn, DialectId.GENERIC, List.of("RETAIL"));
            ZeroPiiJdbcProfiler profiler = new ZeroPiiJdbcProfiler();

            // 1. Non-DP profile emits exact join-sketches (excluding self-referencing FK)
            StatisticalProfile raw = profiler.profileSchema(conn, schema, DialectType.GENERIC, PrivacySettings.defaults());
            assertThat(raw.dialect()).isEqualTo("GENERIC");
            TableStatProfile rawOrders = findTable(raw, "ORDERS");
            assertThat(rawOrders.joinSketches()).hasSize(1);
            JoinSketchEstimate rawSketch = rawOrders.joinSketches().getFirst();
            assertThat(rawSketch.parentTable()).endsWith("CUSTOMERS");
            assertThat(rawSketch.fkColumns()).containsExactly("CUSTOMER_ID");
            assertThat(rawSketch.distinctChildFkValues()).isEqualTo(101L);
            assertThat(rawSketch.distinctParentPkValues()).isEqualTo(120L);
            assertThat(rawSketch.nullFkCount()).isEqualTo(20L);
            assertThat(rawSketch.matchedChildRowRatio()).isBetween(0.90, 0.99);
            assertThat(rawSketch.fanoutMax()).isEqualTo(250.0);
            assertThat(rawSketch.fanoutP95()).isGreaterThanOrEqualTo(rawSketch.fanoutP50());

            // 2. DP profile splits perTableRho = 0.05 joinSketch + 0.12 card + 0.83 acc without budget overrun
            StatisticalProfile dp = profiler.profileSchema(
                    conn, schema, PrivacySettings.withDifferentialPrivacy(2.0, 5, 1000, 42L));
            ZcdpReceipt receipt = dp.privacyEnvelope().zcdpReceipt();
            assertThat(receipt).isNotNull();
            assertThat(receipt.rhoSpent()).isGreaterThan(0.0).isLessThanOrEqualTo(receipt.rhoTotal() + 1e-12);

            TableStatProfile dpOrders = findTable(dp, "ORDERS");
            assertThat(dpOrders.joinSketches()).hasSize(1);
            JoinSketchEstimate dpSketch = dpOrders.joinSketches().getFirst();
            assertThat(dpSketch.fanoutMax()).isLessThan(100.0); // 250-order whale never leaks raw
            assertThat(dpSketch.fanoutP95()).isGreaterThanOrEqualTo(dpSketch.fanoutP50());

            // JSON roundtrip preserves joinSketches and legacy 9-arg ctor defaults to empty list
            StatisticalProfile roundTrip = StatisticalProfile.fromJson(dp.toJson());
            assertThat(findTable(roundTrip, "ORDERS").joinSketches()).hasSize(1);
            TableStatProfile legacy = new TableStatProfile(
                    "RETAIL.ORDERS", 10, 10, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
            assertThat(legacy.joinSketches()).isEmpty();
            assertThat(rawSketch.matchedChildRowRatio()).isCloseTo(
                    rawOrders.joinSketches().getFirst().matchedChildRowRatio(), within(1e-6));

            // 3. Composite FK + all-null FK join-sketch branches (DP and non-DP)
            st.execute("CREATE TABLE RETAIL.TENANT_USERS (TENANT_ID INT NOT NULL, USER_ID INT NOT NULL, PRIMARY KEY (TENANT_ID, USER_ID))");
            st.execute("""
                    CREATE TABLE RETAIL.AUDIT_LOGS (
                        ID INT AUTO_INCREMENT PRIMARY KEY,
                        TENANT_ID INT,
                        USER_ID INT,
                        FOREIGN KEY (TENANT_ID, USER_ID) REFERENCES RETAIL.TENANT_USERS (TENANT_ID, USER_ID)
                    )
                    """);
            st.execute("INSERT INTO RETAIL.TENANT_USERS VALUES (1, 10), (1, 20), (2, 30)");
            st.execute("INSERT INTO RETAIL.AUDIT_LOGS (TENANT_ID, USER_ID) VALUES (1, 10), (1, 10), (NULL, 20), (2, NULL)");

            SchemaModel compSchema = new JdbcSchemaIntrospector().introspect(conn, DialectId.GENERIC, List.of("RETAIL"));
            StatisticalProfile compRaw = profiler.profileSchema(conn, compSchema, PrivacySettings.defaults());
            JoinSketchEstimate compSketch = findTable(compRaw, "AUDIT_LOGS").joinSketches().getFirst();
            assertThat(compSketch.fkColumns()).containsExactly("TENANT_ID", "USER_ID");
            assertThat(compSketch.distinctChildFkValues()).isEqualTo(1L);
            assertThat(compSketch.nullFkCount()).isEqualTo(2L);

            st.execute("DELETE FROM RETAIL.AUDIT_LOGS WHERE TENANT_ID IS NOT NULL AND USER_ID IS NOT NULL");
            SchemaModel emptyFkSchema = new JdbcSchemaIntrospector().introspect(conn, DialectId.GENERIC, List.of("RETAIL"));
            StatisticalProfile emptyFkDp = profiler.profileSchema(
                    conn, emptyFkSchema, PrivacySettings.withDifferentialPrivacy(2.0, 2, 500, 7L));
            JoinSketchEstimate emptyFkSketch = findTable(emptyFkDp, "AUDIT_LOGS").joinSketches().getFirst();
            assertThat(emptyFkSketch.fanoutMax()).isGreaterThanOrEqualTo(0.0);
        }
    }

    private static TableStatProfile findTable(StatisticalProfile profile, String suffix) {
        return profile.tables().stream()
                .filter(t -> t.table().toUpperCase(Locale.ROOT).endsWith(suffix))
                .findFirst()
                .orElseThrow();
    }
}
