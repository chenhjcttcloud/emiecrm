package com.emie.crm.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in against a dedicated disposable database, never an application or production database. */
@EnabledIfEnvironmentVariable(named="CRM_DASHBOARD_PERFORMANCE_DB_TEST", matches="1")
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(60)
class DashboardArchiveIndexDatabaseTest {
  private static final String DATABASE = "emiecrm_dashboard_performance_test";
  private static final String INDEX = "legacy_history_target_lookup";
  private static final String INSERT = "INSERT INTO legacy_history_records(id,base_token,table_id,record_id,table_name,payload) VALUES(?,?,?,?,?,?)";
  private DriverManagerDataSource source;
  private JdbcTemplate jdbc;

  @BeforeEach void legacyTable() {
    source = new DriverManagerDataSource("jdbc:mysql://emiecrm-dashboard-performance-fixture:3306/" + DATABASE
        + "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000",
        "root", "fixture-only");
    jdbc = new JdbcTemplate(source);
    assertEquals(DATABASE, jdbc.queryForObject("SELECT DATABASE()", String.class));
    jdbc.execute("DROP TABLE IF EXISTS legacy_history_records");
    jdbc.execute("""
        CREATE TABLE legacy_history_records(
          id VARCHAR(191) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
          base_token VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          table_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          record_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          table_name VARCHAR(200) NOT NULL,payload LONGTEXT NOT NULL,
          UNIQUE KEY legacy_history_source(base_token,table_id,record_id),
          INDEX legacy_history_table(base_token,table_id)
        ) ENGINE=InnoDB
        """);
  }

  private void migrate() {
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
  }

  private void assertLookupIndex() {
    assertEquals(List.of("table_name", "record_id"), jdbc.queryForList(
        "SELECT column_name FROM information_schema.statistics WHERE table_schema=DATABASE()"
            + " AND table_name='legacy_history_records' AND index_name=? ORDER BY seq_in_index", String.class, INDEX));
  }

  @Test void existingArchiveIsPreservedAndMigrationCanRunRepeatedly() {
    jdbc.update(INSERT, "target", "original-base", "targets", "target-record", "销售业绩目标",
        "{ \"values\": { \"日期\": \"2026-11-01\", \"已完成（订单）\": \"¥1.25\" } }\n");
    jdbc.update(INSERT, "malformed", "original-base", "other", "original-record", "其他原始归档", "preserve even malformed JSON");
    List<Map<String, Object>> original = jdbc.queryForList("SELECT * FROM legacy_history_records ORDER BY id");
    migrate();
    assertLookupIndex();
    assertEquals(original, jdbc.queryForList("SELECT * FROM legacy_history_records ORDER BY id"));
    migrate();
    assertLookupIndex();
    assertEquals(original, jdbc.queryForList("SELECT * FROM legacy_history_records ORDER BY id"));
  }

  @Test void freshSchemaUsesTheLookupIndexWithoutSortingOrScanningUnrelatedArchives() {
    jdbc.execute("DROP TABLE legacy_history_records");
    migrate();
    assertLookupIndex();
    var rows = new ArrayList<Object[]>();
    for (int index = 0; index < 1000; index++) rows.add(new Object[]{"other-" + index, "base", "other", "record-" + index,
        "其他原始归档", "x".repeat(2048)});
    for (int index = 0; index < 8; index++) rows.add(new Object[]{"target-" + index, "base", "targets", "target-" + index,
        "销售业绩目标", "{\"values\":{}}"});
    jdbc.batchUpdate(INSERT, rows);
    jdbc.execute("ANALYZE TABLE legacy_history_records");
    var plan = jdbc.queryForMap("EXPLAIN " + LegacyTargetPerformance.ARCHIVE_SELECT, "销售业绩目标");
    assertEquals(INDEX, plan.get("key"));
    assertTrue(((Number)plan.get("rows")).longValue() <= 16, "Only the requested archive should be examined");
    assertFalse(Objects.toString(plan.get("Extra"), "").contains("filesort"));
    var matching = jdbc.queryForList(LegacyTargetPerformance.ARCHIVE_SELECT, "销售业绩目标");
    assertEquals(8, matching.size());
    assertEquals("target-0", matching.getFirst().get("record_id"));
    assertEquals("target-7", matching.getLast().get("record_id"));
  }
}
