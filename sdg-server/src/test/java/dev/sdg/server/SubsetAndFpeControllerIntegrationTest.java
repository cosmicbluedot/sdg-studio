package dev.sdg.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class SubsetAndFpeControllerIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired
    MockMvc mvc;

    @Test
    void plansSubsetOfflineAndPreviewsFpeRoundTrip() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"phase3-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":42,\"defaultRows\":20}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/phase3-ws/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("""
                                CREATE TABLE countries (code VARCHAR(2) PRIMARY KEY);
                                CREATE TABLE customers (id INT PRIMARY KEY, country_code VARCHAR(2) REFERENCES countries(code));
                                CREATE TABLE orders (id INT PRIMARY KEY, customer_id INT REFERENCES customers(id));
                                CREATE TABLE order_items (id INT PRIMARY KEY, order_id INT REFERENCES orders(id));
                                """))
                .andExpect(status().isOk());

        // 1. Offline static subset plan
        mvc.perform(post("/api/v1/projects/phase3-ws/subset/plan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "subset": {
                                    "enabled": true,
                                    "anchorTable": "public.orders",
                                    "mode": "PERCENT",
                                    "percent": 10,
                                    "fullCopyTables": ["public.countries"],
                                    "includeDownward": true,
                                    "includeUpward": true
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.anchorTable").value("public.orders"))
                .andExpect(jsonPath("$.tables.length()").value(4));

        // 2. FPE credit card preview (BIN + Luhn + round-trip)
        mvc.perform(post("/api/v1/projects/phase3-ws/mask/fpe-preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "strategy": "FPE_CREDIT_CARD",
                                  "fpeConfig": { "tweak": "pci-card", "preservePrefix": 6, "preserveCheckDigit": true },
                                  "samples": ["4111-1111-1111-1111", "4242-4242-4242-4242"],
                                  "seed": 42,
                                  "maskSecret": "test-salt"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reversible").value(true))
                .andExpect(jsonPath("$.effectiveTweak").value("pci-card"))
                .andExpect(jsonPath("$.collisionFreeInSample").value(true))
                .andExpect(jsonPath("$.rows[0].roundTripOk").value(true))
                .andExpect(jsonPath("$.rows[0].luhnValid").value(true))
                .andExpect(jsonPath("$.rows[0].formatPreserved").value(true));

        // 3. FPE IBAN preview (mod-97 + round-trip)
        mvc.perform(post("/api/v1/projects/phase3-ws/mask/fpe-preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "strategy": "FPE_IBAN",
                                  "samples": ["DE89 3704 0044 0532 0130 00"],
                                  "seed": 42
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].roundTripOk").value(true))
                .andExpect(jsonPath("$.rows[0].ibanValid").value(true));
    }
}
