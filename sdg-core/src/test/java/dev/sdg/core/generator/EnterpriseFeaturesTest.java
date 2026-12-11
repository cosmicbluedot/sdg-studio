package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class EnterpriseFeaturesTest {

    @Test
    void realisticDistributionsAndBusinessDaysOnly() throws Exception {
        String ddl = """
                CREATE TABLE APP.TRADES (
                    ID INT PRIMARY KEY,
                    AGE INT NOT NULL,
                    ORDER_AMT DECIMAL(10, 2) NOT NULL,
                    TRADE_DATE DATE NOT NULL,
                    SETTLE_DATE DATE NOT NULL,
                    LEGACY_TRADE_DT INT NOT NULL
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(101L);
        cfg.setReferenceDate("2026-12-10");
        TableConfig tc = new TableConfig();
        tc.setRows(200);

        ColumnRuleConfig normalAge = new ColumnRuleConfig();
        normalAge.setType(GeneratorType.RANGE);
        normalAge.setMin(BigDecimal.valueOf(18));
        normalAge.setMax(BigDecimal.valueOf(90));
        normalAge.setDistribution("NORMAL");
        normalAge.setMean(BigDecimal.valueOf(42));
        normalAge.setStdDev(BigDecimal.valueOf(8));
        tc.getColumns().put("AGE", normalAge);

        ColumnRuleConfig logNormalAmt = new ColumnRuleConfig();
        logNormalAmt.setType(GeneratorType.RANGE);
        logNormalAmt.setMin(BigDecimal.valueOf(10));
        logNormalAmt.setMax(BigDecimal.valueOf(5000));
        logNormalAmt.setDistribution("LOG_NORMAL");
        tc.getColumns().put("ORDER_AMT", logNormalAmt);

        ColumnRuleConfig tradeDate = new ColumnRuleConfig();
        tradeDate.setType(GeneratorType.RANGE);
        tradeDate.setStartDate("2025-01-01");
        tradeDate.setEndDate("2026-12-10");
        tradeDate.setDistribution("RECENT_WEIGHTED");
        tradeDate.setBusinessDaysOnly(true);
        tc.getColumns().put("TRADE_DATE", tradeDate);

        ColumnRuleConfig settleDate = new ColumnRuleConfig();
        settleDate.setType(GeneratorType.RELATIVE_DATE);
        settleDate.setAfterColumn("TRADE_DATE");
        settleDate.setMinDays(1);
        settleDate.setMaxDays(5);
        settleDate.setBusinessDaysOnly(true);
        tc.getColumns().put("SETTLE_DATE", settleDate);

        ColumnRuleConfig legacyDate = new ColumnRuleConfig();
        legacyDate.setType(GeneratorType.LEGACY_DATE);
        legacyDate.setFormat("yyyyMMdd");
        legacyDate.setStartDate("2026-01-01");
        legacyDate.setEndDate("2026-12-10");
        legacyDate.setBusinessDaysOnly(true);
        tc.getColumns().put("LEGACY_TRADE_DT", legacyDate);

        cfg.getTables().put("APP.TRADES", tc);

        List<GeneratedRow> rows = new ArrayList<>();
        new SyntheticDataGenerator().generate(schema, cfg, new RowSink() {
            @Override
            public void onRow(GeneratedRow row) {
                rows.add(row);
            }
        }, Path.of("."), ExistingKeyProvider.EMPTY);

        assertThat(rows).hasSize(200);

        double sumAge = 0;
        int recentHalfCount = 0;
        int smallOrderCount = 0;
        LocalDate midpoint = LocalDate.of(2026, 1, 1);
        DateTimeFormatter legacyFmt = DateTimeFormatter.ofPattern("yyyyMMdd");

        for (GeneratedRow row : rows) {
            int age = ((Number) row.get("AGE")).intValue();
            assertThat(age).isBetween(18, 90);
            sumAge += age;

            BigDecimal amt = (BigDecimal) row.get("ORDER_AMT");
            assertThat(amt.doubleValue()).isBetween(10.0, 5000.0);
            if (amt.doubleValue() < 2000.0) smallOrderCount++;

            LocalDate td = (LocalDate) row.get("TRADE_DATE");
            LocalDate sd = (LocalDate) row.get("SETTLE_DATE");
            LocalDate ld = LocalDate.parse(String.valueOf(row.get("LEGACY_TRADE_DT")), legacyFmt);

            assertThat(td.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
            assertThat(sd.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
            assertThat(ld.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
            assertThat(sd).isAfter(td);
            if (!td.isBefore(midpoint)) recentHalfCount++;
        }

        // NORMAL around mean 42 should center close to 42
        assertThat(sumAge / rows.size()).isBetween(38.0, 46.0);
        // LOG_NORMAL should be right-skewed (most orders in lower portion)
        assertThat(smallOrderCount).isGreaterThan(130);
        // RECENT_WEIGHTED should place significantly more than 50% of dates in the recent half
        assertThat(recentHalfCount).isGreaterThan(120);
    }

    @Test
    void scdType2VersionChainsAreContiguousAndNonOverlapping() throws Exception {
        String ddl = """
                CREATE TABLE DW.MEMBER_HISTORY (
                    HIST_ID INT PRIMARY KEY,
                    MEMBER_NO VARCHAR(20) NOT NULL,
                    PLAN_TIER VARCHAR(20) NOT NULL,
                    EFF_DT DATE NOT NULL,
                    EXP_DT DATE NOT NULL,
                    IS_CURRENT CHAR(1) NOT NULL
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(77L);
        cfg.setReferenceDate("2026-12-10");

        TableConfig tc = new TableConfig();
        tc.setRows(30);
        ColumnRuleConfig memberNo = new ColumnRuleConfig();
        memberNo.setType(GeneratorType.PATTERN);
        memberNo.setMask("MBR-#####");
        tc.getColumns().put("MEMBER_NO", memberNo);

        TableConfig.Scd2Config scd2 = new TableConfig.Scd2Config();
        scd2.setEntityKeyColumn("MEMBER_NO");
        scd2.setEffectiveDateColumn("EFF_DT");
        scd2.setExpirationDateColumn("EXP_DT");
        scd2.setCurrentFlagColumn("IS_CURRENT");
        scd2.setCurrentFlagTrue("Y");
        scd2.setCurrentFlagFalse("N");
        scd2.setOpenEndDate("9999-12-31");
        scd2.setMinVersions(2);
        scd2.setMaxVersions(4);
        scd2.setStartDate("TODAY-2y");
        tc.setScd2(scd2);

        cfg.getTables().put("DW.MEMBER_HISTORY", tc);

        List<GeneratedRow> rows = new ArrayList<>();
        new SyntheticDataGenerator().generate(schema, cfg, new RowSink() {
            @Override
            public void onRow(GeneratedRow row) {
                rows.add(row);
            }
        }, Path.of("."), ExistingKeyProvider.EMPTY);

        assertThat(rows).hasSize(30);

        Map<String, List<GeneratedRow>> byMember = new LinkedHashMap<>();
        for (GeneratedRow row : rows) {
            String key = String.valueOf(row.get("MEMBER_NO"));
            byMember.computeIfAbsent(key, _ -> new ArrayList<>()).add(row);
        }

        // 30 rows with 2..4 versions each -> multiple distinct entities
        assertThat(byMember.size()).isBetween(7, 15);
        LocalDate openEnd = LocalDate.of(9999, 12, 31);

        for (Map.Entry<String, List<GeneratedRow>> entry : byMember.entrySet()) {
            List<GeneratedRow> chain = entry.getValue();
            for (int i = 0; i < chain.size(); i++) {
                GeneratedRow cur = chain.get(i);
                LocalDate eff = (LocalDate) cur.get("EFF_DT");
                LocalDate exp = (LocalDate) cur.get("EXP_DT");
                String flag = String.valueOf(cur.get("IS_CURRENT"));
                boolean isLast = (i == chain.size() - 1);

                assertThat(eff).isBeforeOrEqualTo(exp);
                if (isLast) {
                    assertThat(exp).isEqualTo(openEnd);
                    assertThat(flag).isEqualTo("Y");
                } else {
                    assertThat(flag).isEqualTo("N");
                    LocalDate nextEff = (LocalDate) chain.get(i + 1).get("EFF_DT");
                    assertThat(exp.plusDays(1)).isEqualTo(nextEff);
                }
            }
        }
    }

    @Test
    void correlatedCustomLookupCsvProducesMatchingTuples(@TempDir Path tempDir) throws Exception {
        Path csv = tempDir.resolve("plans.csv");
        Files.writeString(csv, """
                plan_code,plan_name,copay,weight
                GOLD-100,Gold PPO,20.00,80
                SILV-200,Silver HMO,45.00,15
                BRNZ-300,Bronze HDHP,75.00,5
                """);

        String ddl = """
                CREATE TABLE APP.ENROLLMENTS (
                    ENROLL_ID INT PRIMARY KEY,
                    PLAN_CODE VARCHAR(20) NOT NULL,
                    PLAN_NAME VARCHAR(40) NOT NULL,
                    COPAY_AMT DECIMAL(8, 2) NOT NULL
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(99L);
        TableConfig tc = new TableConfig();
        tc.setRows(100);

        TableConfig.LookupGroupConfig lg = new TableConfig.LookupGroupConfig();
        lg.setCsvFile("plans.csv");
        lg.setWeightColumn("weight");
        lg.getColumnMapping().put("PLAN_CODE", "plan_code");
        lg.getColumnMapping().put("PLAN_NAME", "plan_name");
        lg.getColumnMapping().put("COPAY_AMT", "copay");
        tc.getLookupGroups().add(lg);
        cfg.getTables().put("APP.ENROLLMENTS", tc);

        List<GeneratedRow> rows = new ArrayList<>();
        new SyntheticDataGenerator().generate(schema, cfg, new RowSink() {
            @Override
            public void onRow(GeneratedRow row) {
                rows.add(row);
            }
        }, tempDir, ExistingKeyProvider.EMPTY);

        assertThat(rows).hasSize(100);
        Map<String, String> expectedNames = Map.of(
                "GOLD-100", "Gold PPO",
                "SILV-200", "Silver HMO",
                "BRNZ-300", "Bronze HDHP"
        );
        Map<String, BigDecimal> expectedCopays = Map.of(
                "GOLD-100", new BigDecimal("20.00"),
                "SILV-200", new BigDecimal("45.00"),
                "BRNZ-300", new BigDecimal("75.00")
        );

        int goldCount = 0;
        for (GeneratedRow row : rows) {
            String code = String.valueOf(row.get("PLAN_CODE"));
            assertThat(expectedNames).containsKey(code);
            assertThat(row.get("PLAN_NAME")).isEqualTo(expectedNames.get(code));
            assertThat(((BigDecimal) row.get("COPAY_AMT")).compareTo(expectedCopays.get(code))).isZero();
            if ("GOLD-100".equals(code)) goldCount++;
        }
        // Weight 80 / 100 should dominate
        assertThat(goldCount).isGreaterThan(60);
    }

    @Test
    void conditionalRuleAppliesThenOrElseBranch() throws Exception {
        String ddl = """
                CREATE TABLE APP.CUSTOMERS (
                    CUST_ID INT PRIMARY KEY,
                    TIER VARCHAR(10) NOT NULL,
                    DISCOUNT_PCT INT NOT NULL
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(55L);
        TableConfig tc = new TableConfig();
        tc.setRows(60);

        ColumnRuleConfig tierRule = new ColumnRuleConfig();
        tierRule.setType(GeneratorType.CODE_SET);
        tierRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("VIP", 50),
                new ColumnRuleConfig.WeightedValue("STD", 50)
        ));
        tc.getColumns().put("TIER", tierRule);

        ColumnRuleConfig thenRule = new ColumnRuleConfig();
        thenRule.setType(GeneratorType.RANGE);
        thenRule.setMin(BigDecimal.valueOf(20));
        thenRule.setMax(BigDecimal.valueOf(30));

        ColumnRuleConfig elseRule = new ColumnRuleConfig();
        elseRule.setType(GeneratorType.RANGE);
        elseRule.setMin(BigDecimal.valueOf(0));
        elseRule.setMax(BigDecimal.valueOf(5));

        ColumnRuleConfig discountRule = new ColumnRuleConfig();
        discountRule.setType(GeneratorType.CONDITIONAL);
        discountRule.setWhen("#row['TIER'] == 'VIP'");
        discountRule.setThenRule(thenRule);
        discountRule.setElseRule(elseRule);
        tc.getColumns().put("DISCOUNT_PCT", discountRule);

        cfg.getTables().put("APP.CUSTOMERS", tc);

        List<GeneratedRow> rows = new ArrayList<>();
        new SyntheticDataGenerator().generate(schema, cfg, new RowSink() {
            @Override
            public void onRow(GeneratedRow row) {
                rows.add(row);
            }
        }, Path.of("."), ExistingKeyProvider.EMPTY);

        assertThat(rows).hasSize(60);
        for (GeneratedRow row : rows) {
            String tier = String.valueOf(row.get("TIER"));
            int pct = ((Number) row.get("DISCOUNT_PCT")).intValue();
            if ("VIP".equals(tier)) {
                assertThat(pct).isBetween(20, 30);
            } else {
                assertThat(pct).isBetween(0, 5);
            }
        }
    }

    @Test
    void dataMaskerDetectsPiiAndMasksConsistentlyAcrossTables() {
        String ddl = """
                CREATE TABLE CRM.CONTACTS (
                    CONTACT_ID INT PRIMARY KEY,
                    FIRST_NAME VARCHAR(30) NOT NULL,
                    LAST_NAME VARCHAR(30) NOT NULL,
                    EMAIL VARCHAR(80),
                    PHONE_NUMBER VARCHAR(20),
                    SSN VARCHAR(11),
                    CITY VARCHAR(40),
                    ZIP_CODE VARCHAR(10),
                    STATUS VARCHAR(10)
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        List<DataMasker.DetectedPiiColumn> detected = DataMasker.detectPiiColumns(schema.allTables());

        Map<String, DataMasker.MaskStrategy> byCol = new LinkedHashMap<>();
        for (var d : detected) byCol.put(d.column(), d.strategy());

        assertThat(byCol).containsEntry("FIRST_NAME", DataMasker.MaskStrategy.FIRST_NAME);
        assertThat(byCol).containsEntry("LAST_NAME", DataMasker.MaskStrategy.LAST_NAME);
        assertThat(byCol).containsEntry("EMAIL", DataMasker.MaskStrategy.EMAIL);
        assertThat(byCol).containsEntry("PHONE_NUMBER", DataMasker.MaskStrategy.PHONE);
        assertThat(byCol).containsEntry("SSN", DataMasker.MaskStrategy.SSN);
        assertThat(byCol).containsEntry("CITY", DataMasker.MaskStrategy.CITY);
        assertThat(byCol).containsEntry("ZIP_CODE", DataMasker.MaskStrategy.ZIP);
        assertThat(byCol).doesNotContainKey("STATUS");
        assertThat(byCol).doesNotContainKey("CONTACT_ID");

        DataMasker masker1 = new DataMasker(42L, Locale.US);
        DataMasker masker2 = new DataMasker(42L, Locale.US);

        ColumnDef emailCol = new ColumnDef("EMAIL", "VARCHAR(80)", LogicalType.STRING, 80, null, null, true, null, false, false, false);
        ColumnDef shortCol = new ColumnDef("FIRST_NAME", "VARCHAR(8)", LogicalType.STRING, 8, null, null, false, null, false, false, false);

        Object maskedA = masker1.maskValue("alice.smith@corp.com", emailCol, DataMasker.MaskStrategy.EMAIL);
        Object maskedA2 = masker2.maskValue("ALICE.SMITH@CORP.COM", emailCol, DataMasker.MaskStrategy.EMAIL);
        Object maskedB = masker1.maskValue("bob.jones@corp.com", emailCol, DataMasker.MaskStrategy.EMAIL);

        assertThat(maskedA).isEqualTo(maskedA2); // deterministic across tables & case-insensitive
        assertThat(maskedA).isNotEqualTo("alice.smith@corp.com");
        assertThat(maskedA).isNotEqualTo(maskedB);
        assertThat(String.valueOf(maskedA)).endsWith("@example.test");

        // Preserves NULLs and clamps column max length
        assertThat(masker1.maskValue(null, emailCol, DataMasker.MaskStrategy.EMAIL)).isNull();
        Object maskedShort = masker1.maskValue("Bartholomew", shortCol, DataMasker.MaskStrategy.FIRST_NAME);
        assertThat(String.valueOf(maskedShort).length()).isLessThanOrEqualTo(8);
    }
}
