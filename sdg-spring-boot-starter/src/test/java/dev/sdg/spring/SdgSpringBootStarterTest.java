package dev.sdg.spring;

import dev.sdg.spring.test.SdgSeed;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = SdgSpringBootStarterTest.TestApp.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SdgSpringBootStarterTest {

    @SpringBootApplication
    static class TestApp {
        @Bean
        DataSource dataSource() throws Exception {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:sdg_starter_test;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
            ds.setUser("sa");
            ds.setPassword("");

            String schemaSql = new ClassPathResource("sdg/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
                for (String stmt : schemaSql.split(";")) {
                    if (!stmt.isBlank()) {
                        st.execute(stmt.trim());
                    }
                }
            }
            return ds;
        }
    }

    @Autowired
    SdgSeedingService seedingService;

    @Autowired
    DataSource dataSource;

    @Test
    @Order(1)
    @SdgSeed(project = "classpath:sdg/sdg-project.yaml", seed = 777, rollbackAfter = true)
    void seedsRelationalDataWithParentRollupsAndAutoConfiguredService() throws Exception {
        assertThat(seedingService).isNotNull();

        int customers = queryCount("SELECT COUNT(*) FROM customers");
        int orders = queryCount("SELECT COUNT(*) FROM orders");
        int items = queryCount("SELECT COUNT(*) FROM order_items");

        assertThat(customers).isEqualTo(8);
        assertThat(orders).isBetween(8, 16);
        assertThat(items).isGreaterThanOrEqualTo(orders);

        // Verify every order's total_amount equals exact SUM(order_items.line_total)
        int mismatches = queryCount("""
                SELECT COUNT(*) FROM (
                    SELECT o.order_id, o.total_amount, COALESCE(SUM(i.line_total), 0) AS expected_total
                    FROM orders o
                    LEFT JOIN order_items i ON i.order_id = o.order_id
                    GROUP BY o.order_id, o.total_amount
                    HAVING o.total_amount <> COALESCE(SUM(i.line_total), 0)
                ) t
                """);
        assertThat(mismatches).isZero();
    }

    @Test
    @Order(2)
    void verifiesSurgicalRollbackCleanedUpAllSeededRowsAfterPreviousTest() throws Exception {
        assertThat(queryCount("SELECT COUNT(*) FROM order_items")).isZero();
        assertThat(queryCount("SELECT COUNT(*) FROM orders")).isZero();
        assertThat(queryCount("SELECT COUNT(*) FROM customers")).isZero();
    }

    private int queryCount(String sql) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
