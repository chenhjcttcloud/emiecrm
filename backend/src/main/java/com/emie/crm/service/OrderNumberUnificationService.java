package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Statement;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** An explicit, transaction-scoped business-number migration; it never dispatches external work. */
@Service
public class OrderNumberUnificationService {
  public static final String TYPE = "ORDER_NUMBER_UNIFICATION";
  public static final String RESERVATION_ACTOR = "SYSTEM_RENUMBER";
  public static final String RESERVATION_SCOPE = "MIGRATED";
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyMMdd");
  private static final BigInteger MAX_SEQUENCE = BigInteger.valueOf(Long.MAX_VALUE);
  private static final String RESERVATIONS = "SELECT actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed FROM order_number_reservations ORDER BY order_number";
  private final CrmRepository db;

  public OrderNumberUnificationService(CrmRepository db) { this.db = db; }

  @Transactional(readOnly = true, timeout = 600)
  public ObjectNode preview(Actor actor) {
    authorize(actor);
    return plan(current(false), reservations(false), policies(false), transfers());
  }

  @Transactional(timeout = 600)
  public ObjectNode commit(JsonNode supplied, Actor actor) {
    authorize(actor);
    validatePlan(supplied);
    ObjectNode state = current(true);
    var audits = db.rows("SELECT id,payload FROM audit WHERE id=?", supplied.path("auditId").asText());
    if (!audits.isEmpty()) {
      require(audits.size() == 1, "编号迁移审计记录重复，不能重试");
      ObjectNode audit = (ObjectNode)db.parse(audits.getFirst().get("payload").toString()).deepCopy();
      audit.put("id", audits.getFirst().get("id").toString());
      JsonNode restored = audit.has("_archive") ? db.expandAudits(List.of(audit)).getFirst() : audit;
      validateApplied(supplied, restored, state, reservations(true), policies(true));
      return report("ALREADY_APPLIED", supplied, state, state);
    }

    ArrayNode reserved = reservations(true);
    Map<String, ObjectNode> policies = policies(true);
    ObjectNode expected = plan(state, reserved, policies, transfers());
    if (!LegacyHistoryPolicy.same(expected, supplied)) throw new ApiException(409, "订单、编号预留或历史核对记录已变化，请重新预览编号迁移");
    if (supplied.path("mapping").isEmpty()) return report("NO_CHANGES", supplied, state, state);

    ObjectNode next = state.deepCopy();
    Map<String, ObjectNode> orders = index(next.path("orders"));
    List<Object[]> inserts = new ArrayList<>(), policyUpdates = new ArrayList<>();
    for (var assignment : supplied.path("mapping")) {
      String id = assignment.path("id").asText();
      ObjectNode order = orders.get(id);
      order.put("orderNumber", assignment.path("orderNumber").asText());
      order.set("previousOrderNumbers", assignment.path("previousOrderNumbers").deepCopy());
      inserts.add(new Object[]{RESERVATION_ACTOR, RESERVATION_SCOPE, requestId(id),
          java.sql.Date.valueOf(assignment.path("day").asText()), assignment.path("sequence").longValue(),
          assignment.path("orderNumber").asText(), id, true});
      ObjectNode policy = policies.get(id);
      if (policy != null) {
        ObjectNode updated = policy.deepCopy();
        ObjectNode baseline = (ObjectNode)updated.path("baseline");
        baseline.put("orderNumber", order.path("orderNumber").asText());
        baseline.set("previousOrderNumbers", order.path("previousOrderNumbers").deepCopy());
        ObjectNode restored = updated.deepCopy();
        restoreField((ObjectNode)restored.path("baseline"), policy.path("baseline"), "orderNumber");
        restoreField((ObjectNode)restored.path("baseline"), policy.path("baseline"), "previousOrderNumbers");
        require(restored.equals(policy), "编号迁移不能改变历史核对或资金基线");
        require(LegacyHistoryPolicy.contractMatches(order, baseline), "历史编号迁移后合同校验失败");
        policyUpdates.add(new Object[]{db.encode(updated), id});
      }
    }
    long revision = state.path("revision").longValue();
    require(revision < Long.MAX_VALUE, "业务版本已超出范围");
    next.put("revision", revision + 1);
    verifyOnlyNumbersChanged(state, next, supplied.path("mapping"));

    checkBatch(db.jdbc().batchUpdate("INSERT INTO order_number_reservations(actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed) VALUES(?,?,?,?,?,?,?,?)", inserts), inserts.size());
    if (!policyUpdates.isEmpty())
      checkBatch(db.jdbc().batchUpdate("UPDATE legacy_history_order_policy SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?", policyUpdates), policyUpdates.size());
    db.state(next);
    ObjectNode details = db.object().put("type", TYPE).put("migrationId", supplied.path("migrationId").asText())
        .put("planSha256", supplied.path("planSha256").asText()).put("orders", supplied.path("mapping").size())
        .put("revisionBefore", revision).put("revisionAfter", revision + 1)
        .put("stateSha256Before", hash(state)).put("stateSha256After", hash(next))
        .put("unchangedContentSha256", unchangedContentHash(state));
    details.set("mapping", supplied.path("mapping").deepCopy());
    ObjectNode audit = db.object().put("id", supplied.path("auditId").asText()).put("user", actor.name())
        .put("action", "统一历史订单为N编号").put("time", CrmRepository.now());
    audit.set("details", details);
    require(db.jdbc().update("INSERT INTO audit(id,payload) VALUES(?,?)", supplied.path("auditId").asText(), db.encode(audit)) == 1,
        "编号迁移审计保存失败");
    return report("COMMITTED", supplied, state, next);
  }

  private void authorize(Actor actor) {
    actor.require("system.manage"); actor.require("business.read"); actor.require("business.write");
    require(actor.name() != null && !actor.name().isBlank() && actor.name().length() <= 191, "编号迁移操作人无效");
  }

  private ObjectNode current(boolean lock) {
    var state = db.state(lock);
    require(state.isObject() && state.path("orders").isArray() && state.path("revision").isIntegralNumber()
        && state.path("revision").canConvertToLong() && state.path("revision").longValue() >= 0, "业务数据及版本格式无效");
    return (ObjectNode)state;
  }

  private ArrayNode reservations(boolean lock) {
    ArrayNode result = db.array();
    for (var row : db.rows(RESERVATIONS + (lock ? " FOR UPDATE" : ""))) {
      ObjectNode value = result.addObject();
      for (String field : List.of("actor_name", "scope", "request_id", "number_day", "order_number", "order_id")) {
        require(row.get(field) != null, "订单编号预留字段缺失");
        value.put(field, row.get(field).toString());
      }
      require(row.get("sequence_no") != null && row.get("consumed") != null, "订单编号预留字段缺失");
      BigInteger sequence;
      try { sequence = new BigInteger(row.get("sequence_no").toString()); }
      catch (NumberFormatException invalid) { throw new ApiException("订单编号预留流水无效"); }
      require(sequence.signum() > 0 && sequence.compareTo(MAX_SEQUENCE) <= 0, "订单编号预留流水无效");
      value.put("sequence_no", sequence.longValueExact());
      Object used = row.get("consumed");
      boolean consumed = Boolean.TRUE.equals(used) || used instanceof Number n && n.intValue() == 1;
      require(consumed || Boolean.FALSE.equals(used) || used instanceof Number n && n.intValue() == 0, "订单编号预留消费标志无效");
      value.put("consumed", consumed);
    }
    return result;
  }

  private Map<String, ObjectNode> policies(boolean lock) {
    Map<String, ObjectNode> result = new TreeMap<>();
    for (var row : db.rows(LegacyHistoryPolicy.POLICY_SELECT + " ORDER BY order_id" + (lock ? " FOR UPDATE" : ""))) {
      require(row.get("order_id") != null && row.get("payload") != null, "历史编号核对记录缺失");
      String id = row.get("order_id").toString();
      JsonNode payload = db.parse(row.get("payload").toString());
      require(payload.isObject() && result.putIfAbsent(id, (ObjectNode)payload) == null, "历史编号核对记录无效或重复");
    }
    return result;
  }

  private Set<String> transfers() {
    Set<String> result = new HashSet<>();
    for (var row : db.rows("SELECT order_id FROM overseas_tax_transfers")) result.add(Objects.toString(row.get("order_id"), ""));
    return result;
  }

  private record Candidate(ObjectNode order, String previous, Instant created, LocalDate day) {}

  private ObjectNode plan(ObjectNode state, ArrayNode reserved, Map<String, ObjectNode> policies, Set<String> transfers) {
    Map<String, ObjectNode> orders = index(state.path("orders"));
    for (var policy : policies.entrySet()) require(orders.containsKey(policy.getKey())
        && LegacyHistoryPolicy.contractMatches(orders.get(policy.getKey()), policy.getValue().path("baseline")),
        "历史订单与核对基线不一致，不能重编号");
    Map<String, String> used = new HashMap<>(), reservationOwners = new HashMap<>(), reservationById = new HashMap<>();
    Map<LocalDate, Long> maximum = new HashMap<>();
    Set<String> daySequences = new HashSet<>();
    for (var row : reserved) {
      String number = row.path("order_number").asText(), id = row.path("order_id").asText();
      LocalDate day = numberDay(number); long sequence = sequence(number);
      require(day.toString().equals(row.path("number_day").asText()) && sequence == row.path("sequence_no").longValue(), "预留编号与日期流水不一致");
      require(reservationOwners.putIfAbsent(number, id) == null && reservationById.putIfAbsent(id, number) == null
          && daySequences.add(day + ":" + sequence), "订单编号预留重复");
      maximum.merge(day, sequence, Math::max);
    }
    List<Candidate> candidates = new ArrayList<>(); int preserved = 0;
    for (var order : orders.values()) {
      String id = order.path("id").asText();
      register(used, id, id);
      JsonNode supplied = order.path("orderNumber");
      require(supplied.isMissingNode() || supplied.isTextual(), "订单业务编号必须为文本");
      String number = OrderNumbers.display(order);
      require(validText(number) && (!supplied.isTextual() || supplied.asText().isEmpty() || number.equals(supplied.asText())), "订单原业务编号无效");
      register(used, number, id);
      previousNumbers(order);
      String base = OrderNumberService.revisionBase(db, order, number);
      register(used, base, id);
      for (String possible : new String[]{id, base}) if (possible.startsWith("N")) {
        LocalDate day = numberDay(possible); long sequence = sequence(possible);
        String owner = reservationOwners.get(possible);
        require(owner == null || owner.equals(id), "订单N编号已被其他预留占用");
        maximum.merge(day, sequence, Math::max);
      }
      if (id.startsWith("N")) require(id.equals(base), "同一订单的内部N编号与业务编号不一致");
      if (number.startsWith("N")) {
        for (var alias : previousNumbers(order)) require(!number.equals(alias.asText()), "原订单编号不能包含当前N编号");
        preserved++; continue;
      }
      require(!reservationById.containsKey(id), "旧订单已绑定其他预留N编号，须先核对原绑定");
      require(!BusinessService.isTaxDeclaration(order) && !transfers.contains(id), "已提交或标记海外退税的旧订单不能直接重编号");
      Instant created = created(order.path("created")); LocalDate day = created.atZone(SHANGHAI).toLocalDate();
      require(day.getYear() >= 2000 && day.getYear() <= 2099, "订单创建日期超出N编号可表示范围");
      ObjectNode policy = policies.get(id);
      require(!LegacyHistoryPolicy.imported(order) || policy != null, "历史订单缺少核对基线，不能重编号");
      if (policy != null) require(LegacyHistoryPolicy.contractMatches(order, policy.path("baseline")), "历史订单与核对基线不一致，不能重编号");
      candidates.add(new Candidate(order, number, created, day));
    }
    candidates.sort(Comparator.comparing(Candidate::created).thenComparing(Candidate::previous).thenComparing(c -> c.order().path("id").asText()));
    ObjectNode plan = db.object().put("version", 1).put("type", TYPE).put("revision", state.path("revision").longValue())
        .put("stateSha256", hash(state)).put("reservationsSha256", hash(reserved)).put("policiesSha256", hash(db.tree(policies)))
        .put("preservedShortNumbers", preserved).put("orders", candidates.size());
    ArrayNode mapping = plan.putArray("mapping");
    for (Candidate candidate : candidates) {
      long previous = maximum.getOrDefault(candidate.day(), 0L);
      require(previous < Long.MAX_VALUE, "当天订单编号流水已超出范围");
      long sequence = previous + 1;
      String number = number(candidate.day(), sequence), id = candidate.order().path("id").asText();
      require(!used.containsKey(number) && !reservationOwners.containsKey(number), "迁移编号与已有订单或预留冲突");
      register(used, number, id); maximum.put(candidate.day(), sequence);
      ObjectNode row = mapping.addObject().put("id", id).put("previousNumber", candidate.previous())
          .put("orderNumber", number).put("day", candidate.day().toString()).put("sequence", sequence);
      ArrayNode aliases = previousNumbers(candidate.order()).deepCopy();
      boolean present = false;
      for (var alias : aliases) if (candidate.previous().equals(alias.asText())) present = true;
      if (!present) aliases.add(candidate.previous());
      require(aliases.size() <= 32, "旧订单编号追溯记录超过32个，不能追加迁移编号");
      for (var alias : aliases) require(!number.equals(alias.asText()), "原订单编号不能包含迁移后的N编号");
      row.set("previousOrderNumbers", aliases);
    }
    String migrationId = "order-number-unification-" + hash(plan);
    plan.put("migrationId", migrationId).put("auditId", auditId(migrationId));
    plan.put("planSha256", hash(plan));
    return plan;
  }

  private Map<String, ObjectNode> index(JsonNode array) {
    Map<String, ObjectNode> result = new LinkedHashMap<>();
    for (var value : array) {
      require(value.isObject() && value.path("id").isTextual() && validText(value.path("id").asText())
          && result.putIfAbsent(value.path("id").asText(), (ObjectNode)value) == null, "订单内部ID无效或重复");
    }
    return result;
  }

  private static void register(Map<String, String> used, String number, String id) {
    String prior = used.putIfAbsent(number, id);
    require(prior == null || prior.equals(id), "订单业务编号与其他订单重复");
  }

  private static boolean validText(String value) {
    return value != null && !value.isBlank() && value.length() <= 191 && value.equals(value.strip())
        && value.chars().noneMatch(Character::isISOControl);
  }

  private ArrayNode previousNumbers(JsonNode order) {
    JsonNode values = order.path("previousOrderNumbers");
    require(values.isMissingNode() || values.isArray() && !values.isEmpty() && values.size() <= 32, "旧订单编号追溯记录须为1至32项数组");
    ArrayNode result = db.array(); Set<String> seen = new HashSet<>();
    for (var value : values) {
      require(value.isTextual() && validText(value.asText()) && seen.add(value.asText()), "旧订单编号追溯记录无效或重复");
      result.add(value.asText());
    }
    return result;
  }

  private static Instant created(JsonNode value) {
    require(value.isTextual() && !value.asText().isBlank() && value.asText().equals(value.asText().strip()), "旧订单缺少有效创建日期，不能推断编号日期");
    String text = value.asText().replace(' ', 'T');
    try { return OffsetDateTime.parse(text).toInstant(); } catch (DateTimeParseException ignored) { }
    try { return LocalDateTime.parse(text).atZone(SHANGHAI).toInstant(); } catch (DateTimeParseException ignored) { }
    try { return LocalDate.parse(text).atStartOfDay(SHANGHAI).toInstant(); } catch (DateTimeParseException ignored) { }
    throw new ApiException("旧订单创建日期无效，不能推断编号日期");
  }

  private static LocalDate numberDay(String number) {
    require(OrderNumberService.isShortNumber(number), "已有N编号格式或日期无效");
    LocalDate day = LocalDate.of(2000 + Integer.parseInt(number.substring(1, 3)), Integer.parseInt(number.substring(3, 5)), Integer.parseInt(number.substring(5, 7)));
    require(number(day, sequence(number)).equals(number), "已有N编号流水格式异常");
    return day;
  }

  private static long sequence(String number) {
    try { return new BigInteger(number.substring(7)).longValueExact(); }
    catch (RuntimeException invalid) { throw new ApiException("N编号流水超出范围"); }
  }

  private static String number(LocalDate day, long sequence) {
    String digits = Long.toString(sequence);
    return "N" + day.format(DAY) + "0".repeat(Math.max(0, 4 - digits.length())) + digits;
  }

  private void validatePlan(JsonNode supplied) {
    require(supplied.isObject() && supplied.path("version").asInt() == 1 && TYPE.equals(supplied.path("type").asText())
        && supplied.path("mapping").isArray() && supplied.path("revision").isIntegralNumber()
        && supplied.path("stateSha256").asText().matches("[a-f0-9]{64}")
        && supplied.path("planSha256").asText().matches("[a-f0-9]{64}"), "编号迁移预览格式无效");
    ObjectNode body = supplied.deepCopy(); body.remove("planSha256");
    require(hash(body).equals(supplied.path("planSha256").asText()), "编号迁移预览内容校验失败");
    String migrationId = body.path("migrationId").asText();
    require(auditId(migrationId).equals(body.path("auditId").asText()), "编号迁移审计身份不一致");
    body.remove(List.of("migrationId", "auditId"));
    require(("order-number-unification-" + hash(body)).equals(migrationId), "编号迁移身份校验失败");
  }

  private void validateApplied(JsonNode supplied, JsonNode audit, ObjectNode state, ArrayNode reservations, Map<String, ObjectNode> policies) {
    JsonNode details = audit.path("details");
    require(TYPE.equals(details.path("type").asText()) && supplied.path("migrationId").equals(details.path("migrationId"))
        && supplied.path("planSha256").equals(details.path("planSha256")) && LegacyHistoryPolicy.same(supplied.path("mapping"), details.path("mapping"))
        && supplied.path("stateSha256").equals(details.path("stateSha256Before")), "编号迁移审计与原预览不一致，不能重试");
    require(state.path("revision").longValue() >= details.path("revisionAfter").longValue(), "当前业务版本早于编号迁移结果");
    Map<String, ObjectNode> orders = index(state.path("orders")); Map<String, JsonNode> byNumber = new HashMap<>();
    for (var row : reservations) require(byNumber.putIfAbsent(row.path("order_number").asText(), row) == null, "迁移后的编号预留重复");
    for (var row : supplied.path("mapping")) {
      String id = row.path("id").asText(); ObjectNode order = orders.get(id); JsonNode reserved = byNumber.get(row.path("orderNumber").asText());
      require(order != null && row.path("orderNumber").equals(order.path("orderNumber"))
          && row.path("previousOrderNumbers").equals(order.path("previousOrderNumbers")), "迁移后的订单编号或旧号追溯记录不一致");
      require(reserved != null && id.equals(reserved.path("order_id").asText()) && reserved.path("consumed").asBoolean()
          && RESERVATION_ACTOR.equals(reserved.path("actor_name").asText()) && RESERVATION_SCOPE.equals(reserved.path("scope").asText())
          && requestId(id).equals(reserved.path("request_id").asText()) && row.path("day").equals(reserved.path("number_day"))
          && row.path("sequence").longValue() == reserved.path("sequence_no").longValue(), "迁移后的编号预留归属不一致");
      ObjectNode policy = policies.get(id);
      require(!LegacyHistoryPolicy.imported(order) || policy != null, "迁移后的历史订单缺少核对记录");
      if (policy != null) require(LegacyHistoryPolicy.contractMatches(order, policy.path("baseline"))
          && order.path("previousOrderNumbers").equals(policy.path("baseline").path("previousOrderNumbers")), "迁移后的历史核对基线不一致");
    }
  }

  private void verifyOnlyNumbersChanged(ObjectNode before, ObjectNode after, JsonNode mapping) {
    ObjectNode restored = after.deepCopy(); restoreField(restored, before, "revision");
    Map<String, ObjectNode> original = index(before.path("orders")), restoredOrders = index(restored.path("orders"));
    for (var row : mapping) for (String field : List.of("orderNumber", "previousOrderNumbers"))
      restoreField(restoredOrders.get(row.path("id").asText()), original.get(row.path("id").asText()), field);
    require(before.equals(restored) && unchangedContentHash(before).equals(unchangedContentHash(after)), "编号迁移不能改变订单合同、金额、状态或其他业务数据");
  }

  private static void restoreField(ObjectNode target, JsonNode source, String field) {
    if (source.has(field)) target.set(field, source.path(field).deepCopy()); else target.remove(field);
  }

  private static void checkBatch(int[] results, int expected) {
    require(results.length == expected, "编号迁移批量写入条数不一致");
    for (int count : results) require(count == 1 || count == Statement.SUCCESS_NO_INFO, "编号迁移写入冲突，事务已取消");
  }

  private String unchangedContentHash(ObjectNode state) {
    ObjectNode copy = state.deepCopy(); copy.remove("revision");
    for (var order : copy.path("orders")) ((ObjectNode)order).remove(List.of("orderNumber", "previousOrderNumbers"));
    return hash(copy);
  }

  private ObjectNode report(String status, JsonNode plan, ObjectNode before, ObjectNode after) {
    ObjectNode result = db.object().put("status", status).put("migrationId", plan.path("migrationId").asText())
        .put("auditId", plan.path("auditId").asText()).put("planSha256", plan.path("planSha256").asText())
        .put("orders", plan.path("mapping").size()).put("revisionBefore", before.path("revision").longValue())
        .put("revisionAfter", after.path("revision").longValue()).put("stateSha256Before", hash(before))
        .put("stateSha256After", hash(after)).put("unchangedContentSha256", unchangedContentHash(after));
    result.set("mapping", plan.path("mapping").deepCopy()); return result;
  }

  private static String requestId(String id) { return digest("ORDER_NUMBER_UNIFICATION\u0000" + id); }
  private static String auditId(String migrationId) { return UUID.nameUUIDFromBytes((TYPE + "\u0000" + migrationId).getBytes(StandardCharsets.UTF_8)).toString(); }
  private String hash(JsonNode value) { return digest(db.encode(canonical(value))); }
  private JsonNode canonical(JsonNode value) {
    if (value.isObject()) {
      ObjectNode copy = db.object(); TreeMap<String, JsonNode> entries = new TreeMap<>();
      value.properties().forEach(field -> entries.put(field.getKey(), field.getValue()));
      entries.forEach((key, child) -> copy.set(key, canonical(child))); return copy;
    }
    if (value.isArray()) { ArrayNode copy = db.array(); value.forEach(child -> copy.add(canonical(child))); return copy; }
    return value;
  }
  private static String digest(String value) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
    catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }
}
