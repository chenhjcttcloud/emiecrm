package com.emie.crm.tools;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.service.OrderNumberUnificationService;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Explicit CLI only: no application startup, schedules, external APIs, schema changes or credential output. */
public final class OrderNumberUnification {
  private OrderNumberUnification() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 3 || args.length > 4 || !Set.of("preview", "commit").contains(args[0])
        || (args[0].equals("preview") && args.length != 3) || (args[0].equals("commit") && args.length != 4))
      throw new IllegalArgumentException("Usage: preview|commit plan.json expectedDatabase [expectedPlanFileSHA256]");
    String database = env("CRM_DB_NAME", "");
    if (!database.equals(args[2]) || !database.matches("[A-Za-z0-9_]+"))
      throw new IllegalArgumentException("Database does not match explicit migration target");
    String host = env("CRM_DB_HOST", "127.0.0.1"), port = env("CRM_DB_PORT", "3306");
    if (!host.matches("[A-Za-z0-9_.:-]+") || !port.matches("[0-9]{1,5}") || Integer.parseInt(port) < 1 || Integer.parseInt(port) > 65535)
      throw new IllegalArgumentException("Invalid database settings");
    Path planPath = Path.of(args[1]).toAbsolutePath().normalize();
    if (Files.isSymbolicLink(planPath)) throw new IllegalArgumentException("Plan path must not be a symbolic link");
    ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    JsonNode supplied = null;
    if (args[0].equals("commit")) {
      if (Files.size(planPath) > 64L * 1024 * 1024) throw new IllegalArgumentException("Plan exceeds 64 MiB");
      byte[] bytes = Files.readAllBytes(planPath);
      if (!args[3].matches("[a-f0-9]{64}") || !args[3].equals(sha256(bytes)))
        throw new IllegalArgumentException("Plan file SHA256 does not match the exact preview file");
      supplied = mapper.readTree(bytes);
    }
    var datasource = new DriverManagerDataSource(); datasource.setDriverClassName("com.mysql.cj.jdbc.Driver");
    datasource.setUrl("jdbc:mysql://" + host + ":" + port + "/" + database
        + "?tinyInt1isBit=false&serverTimezone=UTC&useUnicode=true&characterEncoding=UTF-8&allowPublicKeyRetrieval=true&useSSL=false");
    datasource.setUsername(env("CRM_DB_USER", "")); datasource.setPassword(env("CRM_DB_PASSWORD", ""));
    var db = new CrmRepository(new JdbcTemplate(datasource), mapper);
    if (!database.equals(db.jdbc().queryForObject("SELECT DATABASE()", String.class)))
      throw new IllegalArgumentException("Connected database does not match explicit migration target");
    var service = new OrderNumberUnificationService(db);
    var actor = new Actor("订单编号迁移（运维）", "迁移运维", Set.of("system.manage", "business.read", "business.write"));
    var transaction = new TransactionTemplate(new DataSourceTransactionManager(datasource));
    transaction.setTimeout(600); transaction.setReadOnly(args[0].equals("preview"));
    JsonNode input = supplied;
    JsonNode result = transaction.execute(status -> args[0].equals("preview") ? service.preview(actor) : service.commit(input, actor));
    Path output = args[0].equals("preview") ? planPath : planPath.resolveSibling(planPath.getFileName() + ".commit.json");
    byte[] bytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(result);
    writePrivate(output, bytes);
    ObjectNode summary = mapper.createObjectNode().put("mode", args[0]).put("database", database)
        .put("migrationId", result.path("migrationId").asText()).put("planSha256", result.path("planSha256").asText())
        .put("orders", result.path("orders").asInt()).put("file", output.toString()).put("fileSha256", sha256(bytes));
    for (String field : List.of("status", "revision", "revisionBefore", "revisionAfter", "preservedShortNumbers", "unchangedContentSha256"))
      if (result.has(field)) summary.set(field, result.path(field));
    System.out.println(mapper.writeValueAsString(summary));
  }

  private static void writePrivate(Path path, byte[] bytes) throws Exception {
    if (Files.isSymbolicLink(path)) throw new IllegalArgumentException("Output must not be a symbolic link");
    Files.createDirectories(path.getParent());
    Path temporary = Files.createTempFile(path.getParent(), ".order-number-plan-", ".tmp",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    try {
      Files.write(temporary, bytes);
      Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
    } finally { Files.deleteIfExists(temporary); }
  }

  private static String sha256(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
  private static String env(String key, String fallback) {
    String value = System.getenv(key); return value == null || value.isBlank() ? fallback : value;
  }
}
