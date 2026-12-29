package com.emie.crm.tools;

import static com.emie.crm.common.audit.AuditCompression.sha256;
import static com.emie.crm.tools.LegacyPrepaymentDetailsImport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class LegacyPrepaymentDetailsImportTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SOURCE = "a".repeat(64);
  private static final String STAMP = "2026-01-01T10:00:00.001+08:00";
  private static final byte[] PNG = Base64.getDecoder().decode(
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=");
  private static final String HASH = sha256(PNG);
  @TempDir Path input;
  private final ObjectNode manifest = JSON.createObjectNode().put("version", 1).put("sourceSha256", SOURCE);
  private final ObjectNode state = JSON.createObjectNode();
  private final ObjectNode history = JSON.createObjectNode();
  private final List<Map<String, Object>> sources = new ArrayList<>(), files = new ArrayList<>(), audits = new ArrayList<>();
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final CrmRepository db = new CrmRepository(jdbc, JSON) {
    @Override public JsonNode state(boolean lock) { return state; }
    @Override public List<Map<String, Object>> rows(String sql, Object... params) {
      if (sql.contains("FROM legacy_history_records")) return List.of(Map.of(
          "id", "archive", "record_id", "9007199254740993", "payload", history.toString()));
      if (sql.contains("FROM legacy_prepayment_sources")) return sources;
      if (sql.contains("FROM legacy_prepayment_files")) return files;
      if (sql.contains("FROM audit")) return audits;
      throw new AssertionError(sql);
    }
  };

  @BeforeEach void setUp() throws IOException {
    var row = order(9007199254740993L, "2026-01-00000001", "archive");
    var raw = (ObjectNode) row.path("originalRecord");
    row.put("note", "  00123\n原文  ").put("method", "测试方式").put("total", new BigDecimal("9.12"));
    raw.put(NOTE, row.path("note").asText()).put(METHOD, "option").put(AMOUNT, new BigDecimal("9.12"));
    row.withArray("items").addObject().put("code", "00001");
    row.withArray("paymentDetails").addObject().put("id", 9007199254740995L);
    // The same bytes can appear on multiple lines under different legacy file IDs.
    for (String id : List.of("one", "two")) {
      raw.withArray(FILES).addObject().put("id", id).put("size", PNG.length).put("name", "test.png");
      row.withArray("attachments").addObject().put("fileId", id).put("size", PNG.length)
          .put("name", "test.png").put("sha256", HASH).put("type", "image/png");
    }
    history.put("archiveOnly", true).put("postingEffect", "NONE").put("targetId", "").put("originalAppSnapshotSha256", SOURCE);
    history.putObject("values").put("订单编号", row.path("orderNumber").asText()).put("签单人", "签单人")
        .put("客户名称", "测试").put("审批状态", "已批准").putNull("回款状态").put("预收款金额", new BigDecimal("9.12"));
    var archived = raw.deepCopy();
    archived.remove(FILES);
    history.set("originalRecord", archived);
    var nativeRow = order(9007199254740994L, "2026-01-00000002", "");
    manifest.putArray("rows").add(row).add(nativeRow);
    var order = state.putArray("orders").addObject().put("type", "预收款订单").put("total", 0).put("orderNumber", "N123");
    order.putArray("previousOrderNumbers").add(nativeRow.path("orderNumber").asText());
    order.putObject("legacySource").put("appRecordId", nativeRow.path("recordId").asText());
    Files.write(Files.createDirectory(input.resolve("files")).resolve(HASH), PNG);
    save();
    when(jdbc.queryForObject("SELECT DATABASE()", String.class)).thenReturn("crm_test");
    when(jdbc.queryForObject(startsWith("SELECT JSON_UNQUOTE"), eq(String.class))).thenReturn("sandbox");
    when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (sql.startsWith("INSERT INTO legacy_prepayment_sources(")) {
        sources.add(Map.of("record_id", call.getArgument(1), "order_number", call.getArgument(2), "payload", call.getArgument(3)));
      } else if (sql.startsWith("INSERT INTO legacy_prepayment_files(")) {
        byte[] bytes = call.getArgument(3);
        files.add(Map.of("record_id", call.getArgument(1), "line_no", call.getArgument(2),
            "bytes", bytes.length, "digest", sha256(bytes)));
      } else if (sql.startsWith("INSERT INTO audit(")) {
        audits.add(Map.of("payload", call.getArgument(2)));
      } else throw new AssertionError(sql);
      return 1;
    });
  }

  private static ObjectNode order(long id, String number, String archive) {
    var row = JSON.createObjectNode().put("recordId", String.valueOf(id)).put("orderNumber", number).put("archiveId", archive)
        .put("owner", "签单人").put("customer", "测试").putNull("note").putNull("method").putNull("total")
        .put("created", STAMP).put("updated", STAMP).put("status", "已批准").putNull("collectionStatus");
    var timestamp = OffsetDateTime.parse(STAMP).toInstant().toEpochMilli();
    var raw = row.putObject("originalRecord").put("_id", id).put("_isDeleted", false).put(NUMBER, number)
        .putNull(NOTE).putNull(METHOD).putNull(AMOUNT).put("_createdAt", timestamp).put("_updatedAt", timestamp);
    raw.putObject(OWNER).put("name", "签单人");
    raw.putObject(CUSTOMER).put("name", "测试");
    raw.putArray(FILES);
    for (var field : List.of("attachments", "items", "paymentDetails")) row.putArray(field);
    return row;
  }

  private void save() throws IOException {
    Files.write(input.resolve("manifest.json"), JSON.writeValueAsBytes(manifest));
  }

  private Plan load(String mode, String... ack) throws IOException {
    var args = new ArrayList<>(List.of(mode, input.toString(), "crm_test", "sandbox", SOURCE));
    args.addAll(List.of(ack));
    return read(args.toArray(String[]::new), "crm_test", "sandbox");
  }

  private String preview() throws IOException {
    return apply(load("preview"), db).path("manifestSha256").asText();
  }

  @Test void roundTripPreservesLongIdsTextNullsAndLineOrderWithoutTouchingBusinessData() throws IOException {
    var snapshot = state.deepCopy();
    var digest = preview();
    verifyNoWrites();
    assertThrows(InvalidImport.class, () -> apply(load("verify", digest), db));
    var commit = load("commit", digest);
    var result = apply(commit, db);
    assertTrue(result.path("verified").asBoolean());
    assertFalse(result.path("alreadyImported").asBoolean());
    assertEquals(2, sources.size());
    assertEquals(1, commit.files().size());
    assertEquals(List.of(1, 2), files.stream().map(f -> f.get("line_no")).toList());
    for (int i = 0; i < sources.size(); i++)
      assertEquals(manifest.path("rows").get(i).toString(), sources.get(i).get("payload"));
    assertTrue(apply(commit, db).path("alreadyImported").asBoolean());
    assertTrue(apply(load("verify", digest), db).path("verified").asBoolean());
    assertEquals(1, audits.size());
    assertFalse(audits.toString().contains("原文"));
    verify(jdbc, times(5)).update(anyString(), any(Object[].class));
    assertEquals(snapshot, state);
  }

  @Test void requiresMatchingPreviewHashDatabaseEnvironmentAndSource() throws IOException {
    var digest = preview();
    assertThrows(InvalidImport.class, () -> load("commit"));
    assertThrows(InvalidImport.class, () -> load("verify", "0".repeat(64)));
    var plan = load("commit", digest);
    when(jdbc.queryForObject("SELECT DATABASE()", String.class)).thenReturn("other", "crm_test");
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    when(jdbc.queryForObject(startsWith("SELECT JSON_UNQUOTE"), eq(String.class))).thenReturn("production");
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    manifest.put("sourceSha256", "b".repeat(64));
    save();
    assertThrows(InvalidImport.class, () -> load("commit", digest));
    assertThrows(InvalidImport.class, () -> load("preview"));
    verifyNoWrites();
  }

  @Test void checksEntireArchiveAndBusinessLinkBeforeAnyWrites() throws IOException {
    var plan = load("commit", preview());
    var old = (ObjectNode) history.path("originalRecord");
    old.put(NOTE, "changed");
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    old.put(NOTE, manifest.at("/rows/0/note").asText());
    var orders = state.withArray("orders");
    orders.addObject().put("orderNumber", manifest.at("/rows/0/orderNumber").asText()).put("deletedAt", STAMP);
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    orders.remove(1);
    ((ObjectNode)state.at("/orders/0")).putArray("previousOrderNumbers").add("other");
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    verifyNoWrites();
  }

  @Test void productionRequiresOriginalBlankItemAndNoInventedPaymentRows() {
    var row = (ObjectNode)manifest.at("/rows/1");
    ((ObjectNode)row.path("originalRecord"))
        .put("package_24cc4e__c__option_aadhzeehhkwgs592", "package_24cc4e__c__option_aadhzeehhkwgs1d1")
        .put("package_24cc4e__c__option_aadh7rbqmuuku28e", "package_24cc4e__c__option_aadh7rbqmuukudb5");
    assertThrows(InvalidImport.class, () -> requireProductionDetail(row));
    var line = row.withArray("items").addObject().putNull("name").putNull("model")
        .putNull("qty").putNull("price").put("total", 0);
    line.putArray("sourceColumns").add("商品").add("小计");
    line.putArray("sourceValues").addNull().add(0);
    requireProductionDetail(row);
    line.putNull("total");
    assertThrows(InvalidImport.class, () -> requireProductionDetail(row));
    line.put("total", 0);
    row.withArray("paymentDetails").addObject();
    assertThrows(InvalidImport.class, () -> requireProductionDetail(row));
    row.putArray("paymentDetails");
    row.withArray("items").add(line.deepCopy());
    assertThrows(InvalidImport.class, () -> requireProductionDetail(row));
  }

  @Test void refusesPartialAndConflictingImportsInsteadOfRepairingOrOverwriting() throws IOException {
    var plan = load("commit", preview());
    sources.add(Map.of("record_id", "unexpected"));
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    sources.clear();
    verifyNoWrites();
    apply(plan, db);
    clearInvocations(jdbc);
    var prior = audits.set(0, Map.of("payload", "{}"));
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    audits.set(0, prior);
    var source = sources.removeLast();
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    sources.add(source);
    files.removeLast();
    assertThrows(InvalidImport.class, () -> apply(plan, db));
    verifyNoWrites();
  }

  @Test void rejectsModifiedFilesSymlinksAndPathTraversal() throws IOException {
    var path = input.resolve("files").resolve(HASH);
    Files.writeString(path, "tampered");
    assertThrows(InvalidImport.class, () -> load("preview"));
    Files.delete(path);
    Files.createSymbolicLink(path, Files.write(input.resolve("outside"), PNG));
    assertThrows(InvalidImport.class, () -> load("preview"));
    ((ObjectNode)manifest.at("/rows/0/attachments/0")).put("sha256", "../outside");
    save();
    assertThrows(InvalidImport.class, () -> load("preview"));
  }

  @Test void rejectsDuplicateOrdersAccessTokensAndMismatchedMetadata() throws IOException {
    var rows = manifest.withArray("rows");
    rows.add(rows.get(1).deepCopy());
    save();
    assertThrows(InvalidImport.class, () -> load("preview"));
    rows.remove(2);
    var file = (ObjectNode) rows.get(0).path("originalRecord").path(FILES).get(0);
    file.put("token", "placeholder");
    save();
    assertThrows(InvalidImport.class, () -> load("preview"));
    file.remove("token");
    file.put("size", 1);
    save();
    assertThrows(InvalidImport.class, () -> load("preview"));
  }

  private void verifyNoWrites() {
    verify(jdbc, never()).update(anyString(), any(Object[].class));
  }
}
