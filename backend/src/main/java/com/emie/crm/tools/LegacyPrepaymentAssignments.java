package com.emie.crm.tools;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.service.OrderScopeService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** One-time, operator-supplied archive assignments. No application startup, schema changes or integrations. */
public final class LegacyPrepaymentAssignments {
  private LegacyPrepaymentAssignments() {}
  private static final Actor OPERATOR = new Actor("历史预收款归属初始化（运维）", "管理员", Set.of("system.manage", "business.read"));
  private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  private static final String USAGE = "Usage: preview|commit input.json expectedDatabase expectedEnvironment expectedRevision [inputSha256]";

  static final class InvalidPlan extends IllegalArgumentException {
    InvalidPlan(String message) { super(message); }
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new InvalidPlan(message);
  }

  public static void main(String[] args) {
    try {
      check(args.length == 5 || args.length == 6, USAGE);
      var path = Path.of(args[1]);
      check(Files.size(path) <= 10L * 1024 * 1024, "Input exceeds 10 MiB");
      var request = parse(args, Files.readAllBytes(path), System.getenv("CRM_DB_NAME"), System.getenv("CRM_JST_ENV"));
      String host = System.getenv().getOrDefault("CRM_DB_HOST", "127.0.0.1");
      String port = System.getenv().getOrDefault("CRM_DB_PORT", "3306");
      check(host.matches("[A-Za-z0-9_.:-]+") && port.matches("[0-9]{1,5}"), "Invalid database settings");
      var source = new DriverManagerDataSource();
      source.setDriverClassName("com.mysql.cj.jdbc.Driver");
      source.setUrl("jdbc:mysql://" + host + ":" + port + "/" + request.database()
          + "?tinyInt1isBit=false&serverTimezone=UTC&useUnicode=true&characterEncoding=UTF-8&allowPublicKeyRetrieval=true&useSSL=false");
      source.setUsername(System.getenv("CRM_DB_USER"));
      source.setPassword(System.getenv("CRM_DB_PASSWORD"));
      var db = new CrmRepository(new JdbcTemplate(source), JSON);
      var service = new OrderScopeService(db, request.environment());
      var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
      tx.setReadOnly(!request.commit());
      tx.setTimeout(120);
      ObjectNode summary = tx.execute(status -> apply(request, db, service));
      System.out.println(JSON.writeValueAsString(summary));
    } catch (Exception failure) {
      // Parser and JDBC exception messages may include the input, connection details or business values.
      System.err.println(failure instanceof InvalidPlan ? failure.getMessage()
          : "Prepayment assignment failed (" + failure.getClass().getSimpleName() + ")");
      System.exit(1);
    }
  }

  record Request(boolean commit, String database, String environment, long revision, String inputSha256, JsonNode rows) {}

  static Request parse(String[] args, byte[] bytes, String database, String environment) throws Exception {
    boolean commit = args.length == 6 && "commit".equals(args[0]);
    check(commit || args.length == 5 && "preview".equals(args[0]), USAGE);
    check(args[2].matches("[A-Za-z0-9_]+") && args[2].equals(database), "Database mismatch");
    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    check(!commit || sha.equals(args[5]), "Commit requires the exact inputSha256 from preview");
    JsonNode input = JSON.readTree(bytes);
    check(input.isObject() && input.size() == 3 && input.path("rows").isArray() && !input.path("rows").isEmpty(),
        "Expected environment, revision and a nonempty rows array");
    check(Set.of("production", "sandbox").contains(args[3]) && args[3].equals(environment)
        && args[3].equals(input.path("environment").textValue()), "Environment mismatch");
    var revision = input.path("revision");
    check(revision.isIntegralNumber() && revision.canConvertToLong() && revision.asLong() >= 0
        && args[4].equals(revision.asText()), "Expected revision differs from input");
    return new Request(commit, database, environment, revision.asLong(), sha, input.path("rows"));
  }

  static ObjectNode apply(Request request, CrmRepository db, OrderScopeService service) {
    // Acquire the same writer lock as the scope editor before the first consistent read.
    if (request.commit()) db.lockState();
    check(request.database().equals(db.jdbc().queryForObject("SELECT DATABASE()", String.class)), "Connected database mismatch");
    String auditId = "legacy-prepayment-assignments-v1-" + request.environment();
    check(db.rows("SELECT id FROM audit WHERE id=?", auditId).isEmpty(),
        "Initial assignments already applied. Use the scope editor for subsequent changes.");
    var config = service.settings(OPERATOR);
    check(request.environment().equals(config.path("environment").textValue())
        && request.revision() == config.path("revision").asLong(-1), "Order scope environment or revision changed");
    var shops = new HashSet<String>();
    for (var department : config.path("departments"))
      for (var shop : department.path("shops")) shops.add(shop.path("id").textValue());
    var archive = new HashMap<String, ObjectNode>();
    var numbers = new HashSet<String>();
    for (var row : service.prepaymentAssignments(OPERATOR)) {
      String id = row.path("id").asText("");
      check(row.path("archiveOnly").asBoolean() && id.startsWith("legacy-prepayment-")
          && row.path("shopId").isTextual() && row.path("etag").isTextual() && !row.path("etag").textValue().isBlank()
          && !row.path("orderNumber").asText("").isBlank() && numbers.add(row.path("orderNumber").asText())
          && archive.put(id, row) == null, "Invalid or duplicate archive data");
    }
    // A duplicate, malformed or superseded raw record is intentionally absent from the UI.
    // Reject an incomplete initialization even when the operator exported that filtered list.
    Long count = db.jdbc().queryForObject(
        "SELECT COUNT(*) FROM legacy_history_records WHERE table_id='legacy_advance_20261214'", Long.class);
    check(count != null && count == archive.size(), "Archive contains rows unavailable for assignment");
    var groups = new TreeMap<String, List<ObjectNode>>();
    int pending = 0, existing = 0;
    for (var input : request.rows()) {
      String id = input.path("id").textValue(), shop = input.path("shopId").textValue();
      var row = archive.remove(id);
      check(input.size() == 3 && row != null && row.path("orderNumber").equals(input.path("orderNumber")),
          "Unknown, duplicated or mismatched archive row");
      check(shop != null && (shop.isEmpty() || shops.contains(shop)), "Missing or unconfigured shop");
      String previous = row.path("shopId").textValue();
      check(previous.isEmpty() || previous.equals(shop), "Existing assignment conflicts with input");
      if (shop.isEmpty()) pending++;
      else if (!previous.isEmpty()) existing++;
      else groups.computeIfAbsent(shop, ignored -> new ArrayList<>()).add(
          db.object().put("id", id).put("etag", row.path("etag").textValue()));
    }
    check(archive.isEmpty(), "Input must include every archived prepayment");
    var result = db.object().put("mode", request.commit() ? "commit" : "preview").put("inputSha256", request.inputSha256())
        .put("revision", request.revision()).put("total", request.rows().size()).put("pending", pending)
        .put("existing", existing).put("toAssign", request.rows().size() - pending - existing);
    if (!request.commit()) return result;
    long revision = request.revision();
    for (var group : groups.entrySet()) {
      var rows = group.getValue();
      for (int start = 0; start < rows.size(); start += 100) {
        var body = db.object().put("revision", revision).put("environment", request.environment()).put("shopId", group.getKey());
        body.putArray("orders").addAll(rows.subList(start, Math.min(start + 100, rows.size())));
        var saved = service.assign(OPERATOR, body);
        check(saved.path("revision").asLong(-1) == revision + 1, "Assignment did not advance the revision");
        revision++;
      }
    }
    result.put("finalRevision", revision);
    // A stable, unique audit key survives quarterly archiving and prevents a replay after manual removal.
    var audit = db.object().put("id", auditId).put("user", OPERATOR.name()).put("time", CrmRepository.now())
        .put("action", "初始化历史预收款归属").set("details", result);
    check(db.jdbc().update("INSERT INTO audit(id,payload) VALUES(?,?)", auditId, db.encode(audit)) == 1, "Audit write failed");
    return result;
  }
}
