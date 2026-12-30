package com.emie.crm.repository;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import com.emie.crm.common.audit.AuditCompression;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationEventPublisherAware;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class CrmRepository implements ApplicationEventPublisherAware {
  private ApplicationEventPublisher events;
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;

  public CrmRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.mapper = mapper;
  }

  @Override
  public void setApplicationEventPublisher(ApplicationEventPublisher events) {
    this.events = events;
  }

  public void publish(Object event) {
    if (events != null) events.publishEvent(event);
  }

  public JdbcTemplate jdbc() {
    return jdbc;
  }

  public JsonNode parse(String json) {
    try {
      return json == null ? NullNode.instance : mapper.readTree(json);
    } catch (Exception e) {
      throw new IllegalStateException("数据库JSON无效", e);
    }
  }

  public String encode(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (Exception e) {
      throw new IllegalArgumentException("数据无法序列化", e);
    }
  }

  public JsonNode state(boolean lock) {
    return readSnapshot("SELECT payload FROM state WHERE id=1" + (lock ? " FOR UPDATE" : ""), NullNode.instance);
  }

  private volatile JsonNode reportSnapshot;

  /** Keep one raw revision for reports. Callers still apply current permissions and live ERP data. */
  public JsonNode reportState() {
    var cached = reportSnapshot;
    if (cached != null) {
      var revisions = rows("SELECT revision_value AS revision FROM state WHERE id=1");
      if (!revisions.isEmpty() && cached.path("revision").asText().equals(revisions.getFirst().get("revision")))
        return cached.deepCopy();
    }
    var current = state(false);
    var revision = current.path("revision");
    if (revision.isIntegralNumber() && revision.canConvertToLong() && revision.longValue() >= 0)
      reportSnapshot = current.deepCopy();
    return current;
  }

  /** Warehouse selection only needs the catalog, never the full order and customer history. */
  public JsonNode products() {
    return readSnapshot("SELECT JSON_EXTRACT(payload, '$.products') FROM state WHERE id=1", mapper.createArrayNode());
  }

  public JsonNode customers() {
    return readSnapshot("SELECT JSON_EXTRACT(payload, '$.customers') FROM state WHERE id=1", mapper.createArrayNode());
  }

  // Parse the UTF-8 column while the result set is open, avoiding a second full-size String.
  private JsonNode readSnapshot(String sql, JsonNode missingRow) {
    return jdbc.query(sql, rs -> {
      if (!rs.next()) return missingRow;
      try (var stream = rs.getBinaryStream(1)) {
        return stream == null ? NullNode.instance : mapper.readTree(stream);
      } catch (IOException | RuntimeException e) {
        throw new IllegalStateException("数据库JSON无效", e);
      }
    });
  }

  /** Serialize with business writes without transferring or parsing the unused JSON snapshot. */
  public void lockState() {
    jdbc.queryForList("SELECT id FROM state WHERE id=1 FOR UPDATE");
  }

  public void state(JsonNode value) {
    jdbc.update("UPDATE state SET payload=? WHERE id=1", encode(value));
  }

  public List<JsonNode> documents(String table, boolean desc, int limit) {
    if (!Set.of("audit", "receipts").contains(table)) throw new IllegalArgumentException();
    var rows = jdbc.queryForList("SELECT " + (table.equals("audit") ? "id," : "") + "payload FROM " + table
        + " ORDER BY seq " + (desc ? "DESC" : "ASC") + (limit > 0 ? " LIMIT " + limit : ""));
    var entries = rows.stream().map(r -> {
      JsonNode node = parse(r.get("payload").toString());
      if (table.equals("audit")) ((ObjectNode)node).put("id", r.get("id").toString());
      return node;
    }).toList();
    return table.equals("audit") ? expandAudits(entries) : entries;
  }

  public List<JsonNode> expandAudits(List<JsonNode> entries) {
    var cache = new HashMap<String, JsonNode>();
    return entries.stream().map(entry -> {
      if (!entry.has("_archive")) return entry;
      var pointer = entry.path("_archive"); String id = pointer.path("id").asText();
      JsonNode archive = cache.computeIfAbsent(id, key -> {
        var rows = jdbc.queryForList("SELECT content,sha256,record_count FROM audit_archives WHERE id=?", key);
        if (rows.size() != 1) throw new IllegalStateException("日志归档缺失：" + key);
        var row = rows.getFirst();
        var decoded = parse(new String(AuditCompression.restore((byte[]) row.get("content"), row.get("sha256").toString()), StandardCharsets.UTF_8));
        if (!decoded.isArray() || decoded.size() != ((Number)row.get("record_count")).intValue()) throw new IllegalStateException("日志归档条数不一致");
        return decoded;
      });
      int index = pointer.path("index").asInt(-1);
      if (index < 0 || index >= archive.size() || !archive.get(index).path("id").asText().equals(entry.path("id").asText()))
        throw new IllegalStateException("日志归档索引不一致");
      ObjectNode restored = archive.get(index).path("payload").deepCopy();
      restored.put("id", entry.path("id").asText());
      return (JsonNode) restored;
    }).toList();
  }

  public void receipt(JsonNode value) {
    jdbc.update(
        "INSERT INTO receipts(id,payload) VALUES(?,?) ON DUPLICATE KEY UPDATE"
            + " payload=VALUES(payload)",
        value.path("id").asText(),
        encode(value));
  }

  public void audit(String user, String action) {
    jdbc.update(
        "INSERT INTO audit(id,payload) VALUES(?,?)",
        UUID.randomUUID().toString(),
        encode(Map.of("user", user, "action", action, "time", now())));
  }

  public void audit(String user, String action, JsonNode details) {
    String id = UUID.randomUUID().toString();
    jdbc.update("INSERT INTO audit(id,payload) VALUES(?,?)", id,
        encode(Map.of("id", id, "user", user, "action", action, "time", now(), "details", details.deepCopy())));
  }

  public static String now() {
    return new DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(Instant.now());
  }

  public List<Map<String, Object>> rows(String sql, Object... args) {
    var rows = jdbc.queryForList(sql, args);
    for (var row : rows)
      row.replaceAll(
          (k, v) ->
              v instanceof Timestamp t
                  ? new DateTimeFormatterBuilder()
                      .appendInstant(3)
                      .toFormatter()
                      .format(t.toInstant())
                  : v);
    return rows;
  }

  public ObjectNode object() {
    return mapper.createObjectNode();
  }

  public ArrayNode array() {
    return mapper.createArrayNode();
  }

  public JsonNode tree(Object obj) {
    return mapper.valueToTree(obj);
  }
}
