package com.emie.crm.tools;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.service.LegacyHistoryService;
import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs no HTTP server, initializers, scheduled jobs, Feishu requests or ERP dispatch.
 * Large source bundles should run with java -Xmx1536m (or -Xmx2048m after checking available RAM).
 * Schema must already exist; preview never creates tables or writes migration state.
 */
public final class LegacyHistoryMigration {
  private LegacyHistoryMigration() {}
  public static void main(String[] args) throws Exception {
    if (args.length < 5 || args.length > 6 || !Set.of("preview", "commit").contains(args[0]))
      throw new IllegalArgumentException("Usage: preview|commit input.json expectedDatabase expectedSourceSHA256 expectedRevision [expectedInputSHA256]");
    String database = env("CRM_DB_NAME", "");
    if (!database.equals(args[2]) || !database.matches("[A-Za-z0-9_]+"))
      throw new IllegalArgumentException("Database does not match explicit migration target");
    String host = env("CRM_DB_HOST", "127.0.0.1"), port = env("CRM_DB_PORT", "3306");
    if (!host.matches("[A-Za-z0-9_.:-]+") || !port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("Invalid database settings");
    Path path = Path.of(args[1]);
    if (Files.size(path) > 256L * 1024 * 1024) throw new IllegalArgumentException("Migration input exceeds 256 MiB");
    byte[] bytes = Files.readAllBytes(path);
    String inputSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    if (args.length == 6 && (!args[5].matches("[a-f0-9]{64}") || !args[5].equals(inputSha)))
      throw new IllegalArgumentException("Input SHA256 does not match previewed package");
    if (args[0].equals("commit") && args.length != 6)
      throw new IllegalArgumentException("Commit requires the exact input SHA256 reported by preview");
    ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    JsonNode input = mapper.readTree(bytes);
    if (!args[3].matches("[a-f0-9]{64}") || !args[3].equals(input.path("source").path("sha256").asText()))
      throw new IllegalArgumentException("Source SHA256 does not match explicit migration target");
    JsonNode revision = input.has("expectedRevision") ? input.path("expectedRevision")
        : input.path("target").has("expectedRevision") ? input.path("target").path("expectedRevision") : input.path("target").path("revision");
    if (!args[4].matches("[0-9]+") || !revision.isIntegralNumber() || !args[4].equals(revision.asText()))
      throw new IllegalArgumentException("Expected revision does not match migration package");
    var datasource = new DriverManagerDataSource(); datasource.setDriverClassName("com.mysql.cj.jdbc.Driver");
    datasource.setUrl("jdbc:mysql://" + host + ":" + port + "/" + database
        + "?tinyInt1isBit=false&serverTimezone=UTC&useUnicode=true&characterEncoding=UTF-8&allowPublicKeyRetrieval=true&useSSL=false");
    datasource.setUsername(env("CRM_DB_USER", "")); datasource.setPassword(env("CRM_DB_PASSWORD", ""));
    var db = new CrmRepository(new JdbcTemplate(datasource), mapper);
    var service = new LegacyHistoryService(db);
    var actor = new Actor("历史CRM迁移（运维）", "迁移运维", Set.of("system.manage", "business.read", "business.write", "payment.write"));
    var transaction = new TransactionTemplate(new DataSourceTransactionManager(datasource));
    transaction.setTimeout(600); transaction.setReadOnly(args[0].equals("preview"));
    JsonNode result = transaction.execute(status -> args[0].equals("preview")
        ? service.preview(input, inputSha, actor) : service.commit(input, inputSha, actor));
    Path report = path.resolveSibling(path.getFileName() + "." + args[0] + ".json");
    if (!Files.exists(report)) Files.createFile(report, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.setPosixFilePermissions(report, PosixFilePermissions.fromString("rw-------"));
    Files.writeString(report, mapper.writeValueAsString(result));
    System.out.println(mapper.writeValueAsString(result));
  }
  private static String env(String key, String fallback) {
    String value = System.getenv(key); return value == null || value.isBlank() ? fallback : value;
  }
}
