package com.emie.crm.tools;

import static com.emie.crm.common.audit.AuditCompression.sha256;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.service.OrderNumbers;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Separate, immutable source evidence. No application startup, schema changes, business writes or integrations. */
public final class LegacyPrepaymentDetailsImport {
  private LegacyPrepaymentDetailsImport() {}
  private static final String USAGE = "preview|commit|verify directory expectedDatabase expectedEnvironment sourceSha256 [manifestSha256]";
  private static final String AUDIT = "legacy-prepayment-details-v1";
  private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  // API names from the private export's order-object-meta.json. Do not guess fields by position.
  private static final String PREFIX = "package_24cc4e__c__";
  static final String NUMBER = PREFIX + "autoid_aadhze64oicjicd4", NOTE = PREFIX + "text_aadh3nvwsiifg0a7",
      OWNER = PREFIX + "lookup_aadhy62ntragwfd7", CUSTOMER = PREFIX + "lookup_aadhy7lo6j6qwce0",
      AMOUNT = PREFIX + "number_aadh2i34kseeif38", METHOD = PREFIX + "option_aadh2ix3doqby",
      FILES = PREFIX + "attachment_aadh3nvwsiifg70b";

  static final class InvalidImport extends IllegalArgumentException {
    InvalidImport(String message) { super(message); }
  }

  private static void check(boolean condition, String reason) {
    if (!condition) throw new InvalidImport(reason);
  }

  public static void main(String[] args) {
    try {
      var plan = read(args, System.getenv("CRM_DB_NAME"), System.getenv("CRM_JST_ENV"));
      String host = System.getenv().getOrDefault("CRM_DB_HOST", "127.0.0.1");
      String port = System.getenv().getOrDefault("CRM_DB_PORT", "3306");
      check(host.matches("[A-Za-z0-9_.:-]+") && port.matches("[0-9]{1,5}"), "Invalid database settings");
      var source = new DriverManagerDataSource();
      source.setDriverClassName("com.mysql.cj.jdbc.Driver");
      source.setUrl("jdbc:mysql://" + host + ":" + port + "/" + plan.database()
          + "?tinyInt1isBit=false&serverTimezone=UTC&useUnicode=true&characterEncoding=UTF-8&allowPublicKeyRetrieval=true&useSSL=false");
      source.setUsername(System.getenv("CRM_DB_USER"));
      source.setPassword(System.getenv("CRM_DB_PASSWORD"));
      var db = new CrmRepository(new JdbcTemplate(source), JSON);
      var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
      tx.setReadOnly(!plan.commit());
      tx.setTimeout(300);
      ObjectNode result = tx.execute(status -> apply(plan, db));
      System.out.println(JSON.writeValueAsString(result));
    } catch (Exception failure) {
      // JDBC and JSON parser exceptions may include private content.
      System.err.println(failure instanceof InvalidImport ? failure.getMessage()
          : "Prepayment details import failed (" + failure.getClass().getSimpleName() + ")");
      System.exit(1);
    }
  }

  record Plan(String mode, String database, String environment, ObjectNode summary,
              Map<String, JsonNode> rows, Map<String, byte[]> files) {
    boolean commit() { return mode.equals("commit"); }
  }

  private static byte[] readFile(Path path, int limit) throws IOException {
    check(Files.isRegularFile(path, NOFOLLOW_LINKS), "Missing or unsafe input file");
    try (var stream = Files.newInputStream(path, NOFOLLOW_LINKS)) {
      var bytes = stream.readNBytes(limit + 1);
      check(bytes.length > 0 && bytes.length <= limit, "Unexpected input file size");
      return bytes;
    }
  }

  static Plan read(String[] args, String database, String environment) throws IOException {
    check(args.length == 5 && "preview".equals(args[0])
        || args.length == 6 && Set.of("commit", "verify").contains(args[0]), USAGE);
    check(args[2].matches("[A-Za-z0-9_]+") && args[2].equals(database)
        && args[3].equals(environment) && Set.of("production", "sandbox").contains(environment), "Target mismatch");
    boolean production = "emiecrm_prod".equals(database);
    check(!production || "production".equals(environment), "Production environment mismatch");
    var root = Path.of(args[1]).toAbsolutePath().normalize();
    check(Files.isDirectory(root, NOFOLLOW_LINKS) && Files.isDirectory(root.resolve("files"), NOFOLLOW_LINKS),
        "Expected a private directory and files subdirectory");
    var bytes = readFile(root.resolve("manifest.json"), 10 * 1024 * 1024);
    String manifestSha = sha256(bytes);
    check(args.length == 5 || manifestSha.equals(args[5]), "Expected the exact manifestSha256 from preview");
    var manifest = JSON.readTree(bytes);
    check(manifest.isObject() && manifest.size() == 3 && manifest.path("version").isIntegralNumber()
        && "1".equals(manifest.path("version").asText()) && args[4].matches("[a-f0-9]{64}")
        && args[4].equals(manifest.path("sourceSha256").textValue()) && manifest.path("rows").isArray()
        && !manifest.path("rows").isEmpty(), "Invalid manifest or source SHA256");
    var rows = new LinkedHashMap<String, JsonNode>();
    var files = new HashMap<String, byte[]>();
    var numbers = new HashSet<String>();
    var fileIds = new HashSet<String>();
    int archived = 0, notes = 0, methods = 0, items = 0, payments = 0;
    long totalBytes = 0;
    for (var row : manifest.path("rows")) {
      validateRow(row);
      if (production) requireProductionDetail(row);
      check(rows.put(row.path("recordId").textValue(), row) == null && numbers.add(row.path("orderNumber").textValue()),
          "Duplicate record or order number");
      if (!row.path("archiveId").textValue().isEmpty()) archived++;
      if (!row.path("note").asText("").isBlank()) notes++;
      if (!row.path("method").asText("").isBlank()) methods++;
      items += row.path("items").size();
      payments += row.path("paymentDetails").size();
      var originals = row.path("originalRecord").path(FILES);
      for (int i = 0; i < originals.size(); i++) {
        var entry = row.path("attachments").get(i);
        String hash = entry.path("sha256").asText("");
        var original = originals.get(i);
        check(hash.matches("[a-f0-9]{64}") && entry.size() == 5 && entry.path("fileId").isTextual()
            && !entry.path("fileId").textValue().isBlank() && fileIds.add(entry.path("fileId").textValue())
            && entry.path("fileId").equals(original.path("id")) && entry.path("name").isTextual()
            && entry.path("name").equals(original.path("name")) && !original.has("token")
            && entry.path("size").isIntegralNumber() && entry.path("size").equals(original.path("size")),
            "Attachment metadata mismatch");
        // Only digest-derived basenames are used. Pin the validated bytes before opening a transaction.
        if (!files.containsKey(hash)) {
          var content = readFile(root.resolve("files").resolve(hash), 0xffffff);
          check(sha256(content).equals(hash), "Attachment SHA256 mismatch");
          files.put(hash, content);
        }
        var content = files.get(hash);
        totalBytes += content.length;
        check(totalBytes <= 128L * 1024 * 1024 && entry.path("size").asLong() == content.length
            && validImage(content, entry.path("type").asText("")), "Invalid image size or media type");
      }
    }
    int business = rows.size() - archived;
    check(!production || rows.size() == 143 && archived == 142 && fileIds.size() == 151
        && notes == 137 && methods == 142 && items == 143 && payments == 0, "Unexpected production coverage");
    var summary = JSON.createObjectNode().put("mode", args[0]).put("manifestSha256", manifestSha)
        .put("sourceSha256", args[4]).put("records", rows.size()).put("files", fileIds.size())
        .put("archived", archived).put("business", business).put("notes", notes).put("methods", methods)
        .put("items", items).put("paymentDetails", payments).put("bytes", totalBytes);
    return new Plan(args[0], database, environment, summary, rows, files);
  }

  private static boolean validImage(byte[] bytes, String type) {
    return switch (type) {
      case "image/png" -> bytes.length > 8 && ByteBuffer.wrap(bytes).getLong() == 0x89504e470d0a1a0aL;
      case "image/jpeg" -> bytes.length > 3 && bytes[0] == -1 && bytes[1] == (byte)0xd8 && bytes[2] == -1;
      default -> false;
    };
  }

  static void requireProductionDetail(JsonNode row) {
    // The workbook has one blank product line with an explicit zero subtotal on every prepayment.
    // An empty items array would silently omit this evidence. No receipt rows exist in this export.
    var item = row.at("/items/0");
    var columns = item.path("sourceColumns");
    var values = item.path("sourceValues");
    check(row.path("items").size() == 1 && row.path("paymentDetails").isEmpty()
        && item.path("name").isNull() && item.path("model").isNull()
        && item.path("qty").isNull() && item.path("price").isNull()
        && item.path("total").isNumber() && item.path("total").decimalValue().signum() == 0
        && columns.isArray() && !columns.isEmpty() && values.isArray() && columns.size() == values.size(),
        "Unexpected production line or receipt data");
    var raw = row.path("originalRecord");
    check((PREFIX + "option_aadhzeehhkwgs1d1").equals(raw.path(PREFIX + "option_aadhzeehhkwgs592").textValue())
        && (PREFIX + "option_aadh7rbqmuukudb5").equals(raw.path(PREFIX + "option_aadh7rbqmuuku28e").textValue()),
        "Expected approved prepayment source");
  }

  private static void validateRow(JsonNode row) {
    var raw = row.path("originalRecord");
    check(row.isObject() && row.size() == 16 && row.path("recordId").isTextual()
        && row.path("recordId").textValue().matches("[0-9]{1,128}") && row.path("archiveId").isTextual()
        && row.path("orderNumber").isTextual() && row.path("orderNumber").textValue().matches("[0-9]{4}-[0-9]{2}-[0-9]{8}")
        && row.path("owner").isTextual() && row.path("customer").isTextual()
        && (row.path("note").isTextual() || row.path("note").isNull())
        && (row.path("method").isTextual() || row.path("method").isNull())
        && (row.path("total").isNumber() || row.path("total").isNull())
        && "已批准".equals(row.path("status").textValue())
        && (row.path("collectionStatus").isTextual() || row.path("collectionStatus").isNull())
        && row.path("items").isArray() && row.path("paymentDetails").isArray()
        && row.path("attachments").isArray() && raw.path(FILES).isArray()
        && row.path("attachments").size() == raw.path(FILES).size(), "Invalid source row");
    check(raw.path("_id").isIntegralNumber() && row.path("recordId").textValue().equals(raw.path("_id").asText())
        && raw.path("_isDeleted").isBoolean() && !raw.path("_isDeleted").booleanValue()
        && row.path("orderNumber").equals(raw.path(NUMBER)) && row.path("owner").equals(raw.path(OWNER).path("name"))
        && row.path("customer").equals(raw.path(CUSTOMER).path("name")) && row.path("note").equals(raw.path(NOTE))
        && row.path("method").isNull() == raw.path(METHOD).isNull() && same(row.path("total"), raw.path(AMOUNT))
        && row.findValues("token").isEmpty() && raw.findValues("large").isEmpty(),
        "Raw order differs from normalized values or contains private access metadata");
    for (var key : List.of("created", "updated")) {
      var date = OffsetDateTime.parse(row.path(key).asText(""));
      check(ZoneOffset.ofHours(8).equals(date.getOffset())
          && date.toInstant().toEpochMilli() == raw.path("_" + key + "At").asLong(-1), "Source timestamp mismatch");
    }
  }

  // MySQL JSON may change numeric node types or decimal scale. Strings and integral values stay exact.
  private static boolean same(JsonNode left, JsonNode right) {
    return left.equals((a, b) -> a.isNumber() && b.isNumber()
        ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b) ? 0 : 1, right);
  }

  private static void checkSource(Plan plan, CrmRepository db) {
    var unmatched = new HashMap<>(plan.rows());
    for (var record : db.rows("SELECT id,record_id,payload FROM legacy_history_records "
        + "WHERE table_id='legacy_advance_20261214' AND table_name='旧CRM预收款核对'")) {
      var row = unmatched.remove(record.get("record_id").toString());
      var old = db.parse(record.get("payload").toString());
      var values = old.path("values");
      check(row != null && record.get("id").equals(row.path("archiveId").textValue()) && old.path("archiveOnly").asBoolean()
          && "NONE".equals(old.path("postingEffect").textValue()) && old.path("targetId").asText("").isEmpty()
          && plan.summary().path("sourceSha256").equals(old.path("originalAppSnapshotSha256"))
          && row.path("orderNumber").equals(values.path("订单编号")) && row.path("owner").equals(values.path("签单人"))
          && row.path("customer").equals(values.path("客户名称")) && row.path("status").equals(values.path("审批状态"))
          && row.path("collectionStatus").equals(values.path("回款状态")) && same(row.path("total"), values.path("预收款金额"))
          && old.path("originalRecord").isObject(), "Existing archive does not match the manifest");
      var archived = (ObjectNode)old.path("originalRecord");
      for (var avatar : archived.findValues("avatar"))
        if (avatar.path("image") instanceof ObjectNode image) image.remove("large");
      ObjectNode supplied = row.path("originalRecord").deepCopy();
      supplied.remove(FILES);
      check(same(archived, supplied), "Original archive fields differ");
    }
    check(unmatched.size() == plan.summary().path("business").asInt(), "Missing original archive records");
    var orders = db.state(false).path("orders");
    check(orders.isArray(), "Business state is unavailable");
    // Match the visibility rules for archived prepayments, including hidden or deleted live orders.
    var byNumber = new HashMap<String, String>();
    var archiveIds = new HashSet<String>();
    plan.rows().forEach((id, row) -> {
      byNumber.put(row.path("orderNumber").textValue(), id);
      if (!row.path("archiveId").textValue().isEmpty()) archiveIds.add("legacy-prepayment-" + row.path("archiveId").textValue());
    });
    for (var order : orders) {
      String id = order.at("/legacySource/appRecordId").asText("");
      var numbers = new ArrayList<>(OrderNumbers.aliases(order));
      numbers.add(order.path("id").asText(""));
      numbers.add(OrderNumbers.display(order));
      for (var number : numbers)
        check(!archiveIds.contains(number) && id.equals(byNumber.getOrDefault(number, id)), "Business identifier collision");
      var row = plan.rows().get(id);
      if (row == null) continue;
      String number = row.path("orderNumber").textValue();
      check(unmatched.remove(id) != null && row.path("archiveId").textValue().isEmpty()
          && !order.hasNonNull("deletedAt") && "预收款订单".equals(order.path("type").textValue())
          && OrderNumbers.aliases(order).contains(number), "Business order linkage mismatch");
      if ("emiecrm_prod".equals(plan.database())) {
        check("N2604200001".equals(OrderNumbers.display(order)) && "2026-04-00013353".equals(number)
            && same(order.path("total"), JSON.valueToTree(0)) && row.path("total").isNumber()
            && row.path("total").decimalValue().compareTo(BigDecimal.valueOf(2200)) == 0, "Business source baseline changed");
      }
    }
    check(unmatched.isEmpty(), "No matching business order");
  }

  static ObjectNode apply(Plan plan, CrmRepository db) {
    if (plan.commit()) db.lockState();
    check(plan.database().equals(db.jdbc().queryForObject("SELECT DATABASE()", String.class)), "Connected database mismatch");
    String environment = db.jdbc().queryForObject(
        "SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.environment')) FROM order_shop_scope WHERE id=1", String.class);
    check(plan.environment().equals(environment) || environment == null && "sandbox".equals(plan.environment()),
        "Configured environment mismatch");
    checkSource(plan, db);
    var audit = db.rows("SELECT payload FROM audit WHERE id=?", AUDIT);
    boolean existing = !audit.isEmpty();
    if (existing) {
      var previous = db.expandAudits(List.of(db.parse(audit.getFirst().get("payload").toString()))).getFirst();
      check(plan.summary().path("manifestSha256").equals(previous.at("/details/manifestSha256"))
          && plan.summary().path("sourceSha256").equals(previous.at("/details/sourceSha256")), "A different import already exists");
      verify(plan, db);
    } else {
      check(!plan.mode().equals("verify"), "Import not found");
      check(db.rows("SELECT record_id FROM legacy_prepayment_sources LIMIT 1").isEmpty()
          && db.rows("SELECT record_id FROM legacy_prepayment_files LIMIT 1").isEmpty(), "Partial or conflicting import");
      if (plan.commit()) {
        for (var pair : plan.rows().entrySet()) {
          String id = pair.getKey();
          var row = pair.getValue();
          check(db.jdbc().update("INSERT INTO legacy_prepayment_sources(record_id,order_number,payload) VALUES(?,?,?)",
              id, row.path("orderNumber").textValue(), db.encode(row)) == 1, "Source insert failed");
          int line = 0;
          for (var entry : row.path("attachments"))
            check(db.jdbc().update("INSERT INTO legacy_prepayment_files(record_id,line_no,content) VALUES(?,?,?)",
                id, ++line, plan.files().get(entry.path("sha256").textValue())) == 1, "Attachment insert failed");
        }
        verify(plan, db);
        var event = db.object().put("id", AUDIT).put("time", CrmRepository.now()).put("user", "历史预收款导入（运维）")
            .put("action", "补充历史预收款原始明细与附件").set("details", plan.summary());
        check(db.jdbc().update("INSERT INTO audit(id,payload) VALUES(?,?)", AUDIT, db.encode(event)) == 1, "Audit insert failed");
      }
    }
    return plan.summary().deepCopy().put("alreadyImported", existing).put("verified", existing || plan.commit());
  }

  private static void verify(Plan plan, CrmRepository db) {
    var remaining = new HashMap<>(plan.rows());
    for (var saved : db.rows("SELECT record_id,order_number,payload FROM legacy_prepayment_sources")) {
      var expected = remaining.remove(saved.get("record_id"));
      check(expected != null && saved.get("order_number").equals(expected.path("orderNumber").textValue())
          && same(expected, db.parse(saved.get("payload").toString())), "Stored source mismatch");
    }
    check(remaining.isEmpty(), "Incomplete source data");
    int count = 0;
    for (var saved : db.rows("SELECT record_id,line_no,OCTET_LENGTH(content) AS bytes,"
        + "CAST(SHA2(content,256) AS CHAR) AS digest FROM legacy_prepayment_files")) {
      var row = plan.rows().get(saved.get("record_id"));
      int line = ((Number)saved.get("line_no")).intValue();
      check(row != null && line > 0 && line <= row.path("attachments").size(), "Unexpected stored image");
      var expected = row.path("attachments").get(line - 1);
      check(expected.path("size").asLong() == ((Number)saved.get("bytes")).longValue()
          && expected.path("sha256").textValue().equals(saved.get("digest")), "Stored image mismatch");
      count++;
    }
    check(count == plan.summary().path("files").asInt(), "Incomplete image data");
  }
}
