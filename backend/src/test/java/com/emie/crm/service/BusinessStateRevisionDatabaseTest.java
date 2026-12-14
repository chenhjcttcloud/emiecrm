package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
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
import static org.mockito.Mockito.*;

/** Explicit opt-in against a dedicated disposable fixture, never the CRM application database. */
@EnabledIfEnvironmentVariable(named="CRM_STATE_REVISION_DB_TEST", matches="1")
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(45)
class BusinessStateRevisionDatabaseTest {
  private static final String DATABASE = "emiecrm_state_revision_test";
  private static final String URL = "jdbc:mysql://emiecrm-state-revision-fixture:3306/" + DATABASE
      + "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000";
  private final ObjectMapper mapper = new ObjectMapper();
  private DriverManagerDataSource source;
  private JdbcTemplate jdbc;
  private CrmRepository db;
  private BusinessService service;

  @BeforeEach void legacyFixture() {
    source = new DriverManagerDataSource(URL, "root", "fixture-only");
    jdbc = spy(new JdbcTemplate(source));
    assertEquals(DATABASE, jdbc.queryForObject("SELECT DATABASE()", String.class));
    jdbc.execute("DROP TABLE IF EXISTS state");
    jdbc.execute("CREATE TABLE state(id TINYINT PRIMARY KEY,payload LONGTEXT NULL) ENGINE=InnoDB");
    jdbc.update("INSERT INTO state(id,payload) VALUES(1,NULL)");
    db = spy(new CrmRepository(jdbc, mapper));
    service = new BusinessService(db, mock(AssetService.class));
  }

  private void migrate() {
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
  }

  private String fixture(String revision) {
    return "{\"revision\":" + revision + ",\"customers\":[{\"id\":\"c1\",\"name\":\"测试客户\"}],"
        + "\"products\":[{\"id\":\"p1\"}],\"orders\":[{\"id\":\"o1\",\"customer\":\"测试客户\"}]}";
  }

  private void write(String payload) {
    jdbc.update("UPDATE state SET payload=? WHERE id=1", payload);
  }

  private String storedRevision() {
    return jdbc.queryForObject("SELECT revision_value FROM state WHERE id=1", String.class);
  }

  @Test void legacyMigrationBackfillsWithoutChangingPayloadAndCanRunRepeatedly() throws Exception {
    var document = mapper.readTree(fixture("12"));
    ((com.fasterxml.jackson.databind.node.ObjectNode) document).put("padding", "x".repeat(1_000_000));
    String payload = mapper.writeValueAsString(document);
    write(payload);
    migrate();
    assertEquals("12", storedRevision());
    assertEquals(payload, jdbc.queryForObject("SELECT payload FROM state WHERE id=1", String.class));
    assertEquals("STORED GENERATED", jdbc.queryForObject("SELECT EXTRA FROM information_schema.columns"
        + " WHERE table_schema=DATABASE() AND table_name='state' AND column_name='revision_value'", String.class));
    migrate();
    assertEquals("12", storedRevision());
    assertEquals(payload, jdbc.queryForObject("SELECT payload FROM state WHERE id=1", String.class));
  }

  @Test void unchangedRevisionUsesOnlyTheStoredProjectionWithoutFetchingOrParsingPayload() {
    migrate();
    write(fixture("12"));
    clearInvocations(db, jdbc);
    var response = service.state(12L);
    assertEquals(2, response.size());
    assertTrue(response.path("unchanged").asBoolean());
    assertEquals(12L, response.path("revision").asLong());
    verify(jdbc).queryForList("SELECT revision_value AS revision FROM state WHERE id=1", new Object[0]);
    verify(jdbc, times(1)).queryForList(anyString(), any(Object[].class));
    verify(db, never()).state(anyBoolean());
    verify(db, never()).parse(anyString());
  }

  @Test void directSqlAndRepositoryWritesUpdateProjectionAndChangedReadsRemainComplete() throws Exception {
    migrate();
    write(fixture("12"));
    assertTrue(service.state(12L).path("unchanged").asBoolean());
    write(fixture("13"));
    assertEquals("13", storedRevision());
    JsonNode changed = service.state(12L);
    assertFalse(changed.has("unchanged"));
    assertEquals(13L, changed.path("revision").asLong());
    assertEquals(mapper.readTree(fixture("13")).path("customers"), changed.path("customers"));
    assertEquals("p1", changed.path("products").get(0).path("id").asText());
    assertEquals("c1", changed.path("orders").get(0).path("customerId").asText());
    db.state(mapper.readTree(fixture("14")));
    assertEquals("14", storedRevision());
    assertTrue(service.state(14L).path("unchanged").asBoolean());
  }

  @Test void generatedValuesPreserveOriginalJsonUnquoteComparisonForLegacyRevisionShapes() {
    migrate();
    var revisions = List.of("0", "12", "9223372036854775807", "9223372036854775808", "-1", "12.0", "1.2e1",
        "\"12\"", "\"012\"", "\"12.0\"", "\"\"", "null", "true", "[]", "{}",
        "\"" + "9".repeat(10_000) + "\"", "\"非数字\"");
    for (String revision : revisions) {
      write(fixture(revision));
      String original = jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.revision')) FROM state WHERE id=1", String.class);
      assertEquals(original, storedRevision(), revision);
      for (Long known : List.of(0L, 12L, Long.MAX_VALUE)) {
        assertEquals(known.toString().equals(original), service.state(known).path("unchanged").asBoolean(), revision);
      }
    }
    write("{\"customers\":[],\"products\":[],\"orders\":[]}");
    assertNull(storedRevision());
    assertFalse(service.state(0L).has("unchanged"));
  }

  @Test void nullAndMalformedLegacyPayloadsRemainPreservedAndCannotMatchARevision() {
    write("{not-json");
    migrate();
    assertNull(storedRevision());
    assertEquals("{not-json", jdbc.queryForObject("SELECT payload FROM state WHERE id=1", String.class));
    assertThrows(IllegalStateException.class, () -> service.state(0L));
    write("null");
    assertNull(storedRevision());
    assertTrue(service.state(0L).isNull());
    write(null);
    assertNull(storedRevision());
    assertTrue(service.state(0L).isNull());
    jdbc.update("DELETE FROM state WHERE id=1");
    assertTrue(service.state(0L).isNull());
  }
}
