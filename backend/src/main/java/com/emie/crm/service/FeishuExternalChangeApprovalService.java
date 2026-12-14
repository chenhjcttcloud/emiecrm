package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A separate native approval for an observed ERP edit. The original approval is immutable. */
@Service
public class FeishuExternalChangeApprovalService {
  private static final Logger LOG = LoggerFactory.getLogger(FeishuExternalChangeApprovalService.class);
  private static final long LEASE_MS = 120_000;
  private static final Set<String> ACTIVE = Set.of("QUEUED", "SUBMITTING", "UNKNOWN", "PENDING");
  private static final Set<String> TERMINAL = Set.of("APPROVED", "REJECTED", "CANCELED", "DELETED");
  private static final Set<String> RETRYABLE = Set.of("FAILED", "REJECTED", "CANCELED", "DELETED", "STALE");
  private final CrmRepository db;
  private final JushuitanService jst;
  private final FeishuApprovalClient client;
  private final ObjectMapper mapper;
  private final TransactionTemplate tx;
  private final AsyncTaskExecutor executor;
  private final String environment;

  public FeishuExternalChangeApprovalService(CrmRepository db, JushuitanService jst,
      FeishuApprovalClient client, ObjectMapper mapper, PlatformTransactionManager manager,
      @Qualifier("applicationTaskExecutor") AsyncTaskExecutor executor,
      @Value("${CRM_JST_ENV:sandbox}") String environment) {
    this.db = db;
    this.jst = jst;
    this.client = client;
    this.mapper = mapper;
    this.tx = new TransactionTemplate(manager);
    this.executor = executor;
    this.environment = environment;
  }

  public JsonNode submit(String orderId, JsonNode input, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    String openId = actorOpenId(actor);
    require(client.ready("销售订单"), "销售订单飞书审批尚未配置完成");
    String reason = input.path("reason").asText().strip();
    require(!reason.isBlank() && reason.length() <= 200, "请填写本次变更原因（不超过200字）");
    require(!input.path("id").asText().isBlank() && !input.path("fingerprint").asText().isBlank(), "变更编号或版本缺失，请刷新后重试");
    var initial = record(orderId, false);
    requireOriginalApproval(orderId, actor, openId);
    var previous = approval(initial);
    if (previous != null && blocksNewRequest(previous)) {
      requireMayReuse(previous, actor, openId);
      require(sameChange(previous, input), "原变更审批尚未结束，请先同步原审批结果");
      if (input.path("retryOriginal").asBoolean()) {
        requireVersion(previous, input);
        return sync(orderId, actor);
      }
      return jst.externalApprovalPublic(initial);
    }
    if (input.path("retryOriginal").asBoolean()) {
      require(previous != null && "FAILED".equals(previous.path("status").asText()), "该申请不能重新发送，请先同步原审批");
      requireMayReuse(previous, actor, openId);
      requireVersion(previous, input);
      require(sameChange(previous, input), "请沿用原变更申请，不能更换其内容");
      jst.sync(orderId);
      tx.executeWithoutResult(s -> {
        var state = db.state(true);
        var current = record(orderId, true);
        var original = approval(current);
        require(original != null && previous.path("id").equals(original.path("id"))
            && "FAILED".equals(original.path("status").asText()), "变更审批状态已变化，请刷新后重试");
        requireFrozenCurrent(current, original, state);
        original.put("status", "QUEUED").remove("message");
        persist(current, original);
      });
      dispatch(orderId);
      return jst.externalApprovalPublic(record(orderId, false));
    }
    if (previous != null && sameChange(previous, input) && "APPLIED".equals(previous.path("applicationStatus").asText()))
      return jst.externalApprovalPublic(initial);
    if (previous != null && !"APPLIED".equals(previous.path("applicationStatus").asText())) {
      require(RETRYABLE.contains(previous.path("status").asText())
          || "STALE".equals(previous.path("applicationStatus").asText()), "请先同步原变更审批");
      requireVersion(previous, input);
    }

    // This may detect a newer edit. Never approve a browser's stale ERP snapshot.
    jst.sync(orderId);
    String code = client.approvalCode("销售订单");
    var definition = client.definition(code);
    var queued = tx.execute(s -> {
      var state = db.state(true);
      var shipment = record(orderId, true);
      var current = approval(shipment);
      if (current != null && blocksNewRequest(current)) {
        requireMayReuse(current, actor, openId);
        require(sameChange(current, input), "原变更审批尚未结束，请先同步原审批结果");
        return false;
      }
      require(previous == null ? current == null : current != null && previous.path("id").equals(current.path("id")),
          "变更审批状态已变化，请刷新后重试");
      var originalApproval = requireOriginalApproval(orderId, actor, openId);
      requireDifference(shipment, input);
      requireNoReceiptApproval(orderId);
      var candidate = ExternalCreditChange.candidate(mapper, shipment, state, environment);
      var order = order(state, orderId);
      String ownerOpenId = ownerOpenId(order, definition);
      var change = (ObjectNode) shipment.path("externalDifference").deepCopy();
      change.put("reason", reason);
      var beforeOrder = change.path("beforeOrder").isObject() ? change.path("beforeOrder")
          : shipment.path("effectiveOrder").isObject() ? shipment.path("effectiveOrder") : order;
      var form = FeishuSalesApprovalForm.buildExternalChange(mapper, definition, beforeOrder,
          candidate, state.path("products"), change, ownerOpenId);
      var next = mapper.createObjectNode().put("id", "EXA-" + UUID.randomUUID()).put("orderId", orderId)
          .put("changeId", input.path("id").asText()).put("fingerprint", input.path("fingerprint").asText())
          .put("baselineEditVersion", shipment.path("editVersion").asText())
          .put("approvalCode", code).put("openId", openId).put("uuid", UUID.randomUUID().toString())
          .put("status", "QUEUED").put("applicationStatus", "PENDING").put("requestedBy", actor.name())
          .put("reason", reason).put("createdAt", CrmRepository.now());
      next.set("beforeOrder", beforeOrder.deepCopy());
      next.set("effectiveOrder", candidate.deepCopy());
      next.set("originalOrderSnapshot", order.deepCopy());
      next.set("paidSnapshot", order.path("paid").deepCopy());
      next.set("originalApprovalSnapshot", originalApproval.deepCopy());
      next.set("form", form.deepCopy());
      next.set("formOptions", formOptions(definition));
      if (current != null) shipment.withArray("externalApprovalHistory").add(current.deepCopy());
      persist(shipment, next);
      db.audit(actor.name(), "发起聚水潭订单变更飞书审批：" + OrderNumbers.display(order), audit(next));
      return true;
    });
    if (Boolean.TRUE.equals(queued)) dispatch(orderId);
    return jst.externalApprovalPublic(record(orderId, false));
  }

  public JsonNode sync(String orderId, Actor actor) {
    actor.require("business.read");
    synchronize(orderId);
    return jst.externalApprovalPublic(record(orderId, false));
  }

  private void synchronize(String orderId) {
    var shipment = record(orderId, false);
    var current = approval(shipment);
    require(current != null, "该差异尚未提交飞书变更审批");
    String status = current.path("status").asText();
    if ("QUEUED".equals(status)) {
      sendQueued(orderId);
      return;
    }
    if ("SUBMITTING".equals(status) && !expired(current)) return;
    if ("UNKNOWN".equals(status) || ("SUBMITTING".equals(status) && expired(current))) {
      try {
        var instance = client.instance(current.path("uuid").asText());
        verifyInstance(current, instance, true);
        acceptInstance(orderId, current, instance);
      } catch (FeishuApprovalClient.NotFound notFound) {
        // A missing lookup after an uncertain create is not proof that create failed.
        markUnknown(orderId, current, "飞书尚未返回原审批，保留原UUID继续核对，不会新建重复审批");
      }
    } else if ("PENDING".equals(status) || ("APPROVED".equals(status) && !"APPLIED".equals(current.path("applicationStatus").asText()))) {
      var instance = client.instance(current.path("instanceCode").asText());
      verifyInstance(current, instance, false);
      acceptInstance(orderId, current, instance);
    }
    var latest = approval(record(orderId, false));
    if (unappliedApproved(latest)) applyApproved(orderId, latest);
  }

  private void dispatch(String orderId) {
    try {
      executor.execute(() -> {
        try { sendQueued(orderId); }
        catch (RuntimeException failure) { LOG.warn("External Feishu approval dispatch deferred for {} ({})", orderId, failure.getClass().getSimpleName()); }
      });
    } catch (TaskRejectedException rejected) {
      LOG.warn("External Feishu approval queued for scheduler: {}", orderId);
    }
  }

  void sendQueued(String orderId) {
    var prior = approval(record(orderId, false));
    if (prior == null || !"QUEUED".equals(prior.path("status").asText())) return;
    jst.sync(orderId);
    var observed = record(orderId, false);
    if (observed.has("syncError") || !observed.path("externalReadVerified").asBoolean() || observed.path("busy").asBoolean()) {
      tx.executeWithoutResult(s -> {
        db.lockState();
        var shipment = record(orderId, true);
        var current = approval(shipment);
        if (current != null && sameApplication(current, prior) && "QUEUED".equals(current.path("status").asText())) {
          current.put("message", "聚水潭当前内容暂未核验，变更审批仍在队列，稍后自动重试");
          persist(shipment, current);
        }
      });
      return;
    }
    ObjectNode claimed;
    try {
      claimed = tx.execute(s -> {
        var state = db.state(true);
        var shipment = record(orderId, true);
        var current = approval(shipment);
        if (current == null || !prior.path("id").equals(current.path("id")) || !"QUEUED".equals(current.path("status").asText())) return null;
        requireFrozenCurrent(shipment, current, state);
        require(current.path("form").isArray() && !current.path("uuid").asText().isBlank(), "原变更审批提交内容缺失");
        current.put("status", "SUBMITTING").put("attempt", UUID.randomUUID().toString())
            .put("leaseUntil", System.currentTimeMillis() + LEASE_MS);
        persist(shipment, current);
        return current.deepCopy();
      });
    } catch (ApiException changed) {
      markStale(orderId, prior, changed.getMessage());
      return;
    }
    if (claimed == null) return;
    String instanceCode;
    try {
      instanceCode = client.create(claimed.path("approvalCode").asText(), claimed.path("openId").asText(),
          claimed.path("uuid").asText(), (ArrayNode) claimed.path("form"));
      require(instanceCode != null && !instanceCode.isBlank(), "飞书未返回变更审批编号");
    } catch (FeishuApprovalClient.Rejected rejected) {
      finishCreate(orderId, claimed, "FAILED", "", rejected.getMessage());
      return;
    } catch (RuntimeException uncertain) {
      finishCreate(orderId, claimed, "UNKNOWN", "", "飞书变更审批提交结果待核对，请同步原申请，不能重新发起");
      return;
    }
    finishCreate(orderId, claimed, "PENDING", instanceCode, "");
  }

  private void finishCreate(String orderId, JsonNode claimed, String status, String instanceCode, String message) {
    tx.executeWithoutResult(s -> {
      db.lockState();
      var shipment = record(orderId, true);
      var current = approval(shipment);
      if (current == null || !sameApplication(current, claimed) || !"SUBMITTING".equals(current.path("status").asText())
          || !current.path("attempt").equals(claimed.path("attempt"))) return;
      current.put("status", status);
      current.remove(List.of("attempt", "leaseUntil"));
      if (!instanceCode.isBlank()) current.put("instanceCode", instanceCode);
      if (!message.isBlank()) current.put("message", message); else current.remove("message");
      persist(shipment, current);
    });
  }

  private void acceptInstance(String orderId, JsonNode expected, JsonNode instance) {
    tx.executeWithoutResult(s -> {
      db.lockState();
      var shipment = record(orderId, true);
      var current = approval(shipment);
      if (current == null || !sameApplication(current, expected) || "APPLIED".equals(current.path("applicationStatus").asText())) return;
      String status = instance.path("status").asText();
      require("PENDING".equals(status) || TERMINAL.contains(status), "飞书返回了未知审批状态，请稍后核对");
      // A second concurrent older response may not roll a known terminal decision back.
      if (TERMINAL.contains(current.path("status").asText()) && !current.path("status").asText().equals(status)) return;
      verifyInstance(current, instance, current.path("instanceCode").asText().isBlank());
      current.put("instanceCode", instance.path("instance_code").asText()).put("status", status);
      current.remove(List.of("attempt", "leaseUntil", "message"));
      if (TERMINAL.contains(status) && !current.hasNonNull("decidedAt")) current.put("decidedAt", CrmRepository.now());
      if (TERMINAL.contains(status) && !"APPROVED".equals(status)) current.put("applicationStatus", "NOT_APPLICABLE");
      if ("APPROVED".equals(status)) {
        boolean verified = formMatches(current, instance.path("form"));
        current.put("formVerified", verified);
        if (!verified) current.put("applicationStatus", "APPLY_BLOCKED")
            .put("applicationMessage", "飞书审批返回的表单与冻结变更申请不一致或缺失，未更新订单及应收，请核对原申请");
        else if (!"STALE".equals(current.path("applicationStatus").asText())) {
          current.put("applicationStatus", "PENDING");
          current.remove("applicationMessage");
        }
      }
      persist(shipment, current);
      if (TERMINAL.contains(status) && !expected.path("status").asText().equals(status))
        db.audit("飞书审批", "聚水潭订单变更审批结果：" + status + " / " + orderId, audit(current));
    });
  }

  private void applyApproved(String orderId, ObjectNode expected) {
    if ("STALE".equals(expected.path("applicationStatus").asText()) || !expected.path("formVerified").asBoolean()) return;
    // An approval can only authorize the exact ERP observation that was reviewed.
    jst.sync(orderId);
    try {
      tx.executeWithoutResult(s -> {
        db.state(true);
        var shipment = record(orderId, true);
        var current = approval(shipment);
        if (current == null || !sameApplication(current, expected) || !unappliedApproved(current) || !current.path("formVerified").asBoolean()) return;
        jst.applyApprovedExternalChange(orderId, current);
      });
    } catch (ApiException blocked) {
      tx.executeWithoutResult(s -> {
        var state = db.state(true);
        var shipment = record(orderId, true);
        var current = approval(shipment);
        if (current == null || !sameApplication(current, expected) || !unappliedApproved(current)) return;
        boolean stale = !current.path("fingerprint").equals(shipment.path("externalDifference").path("fingerprint"))
            || !current.path("changeId").equals(shipment.path("externalDifference").path("id"));
        if (!stale) {
          try {
            var actualOrder = order(state, orderId).deepCopy();
            var frozenOrder = (ObjectNode) current.path("originalOrderSnapshot").deepCopy();
            actualOrder.remove("updated"); frozenOrder.remove("updated");
            stale = !actualOrder.equals(frozenOrder);
            var original = requireOriginalApproval(orderId, null, "");
            stale |= !original.path("instanceCode").equals(current.path("originalApprovalSnapshot").path("instanceCode"))
                || !original.path("uuid").equals(current.path("originalApprovalSnapshot").path("uuid"));
          } catch (ApiException missingOriginal) { stale = true; }
        }
        current.put("applicationStatus", stale ? "STALE" : "APPLY_BLOCKED").put("applicationMessage", blocked.getMessage());
        persist(shipment, current);
      });
    }
  }

  public ObjectNode flow(String orderId, Actor actor) {
    actor.require("business.read");
    var current = approval(record(orderId, false));
    if (current == null || current.path("instanceCode").asText().isBlank()) {
      var result = FeishuSalesApprovalFlow.empty(mapper, current == null ? "NOT_SUBMITTED" : current.path("status").asText());
      if (current != null && current.has("message")) result.set("message", current.path("message"));
      return result;
    }
    var instance = client.instance(current.path("instanceCode").asText());
    verifyInstance(current, instance, false);
    Map<String, String> names = new HashMap<>();
    for (var row : db.rows("""
        SELECT i.open_id,p.display_name FROM feishu_identities i
        JOIN user_profiles p ON p.name=i.user_name WHERE i.app_id=?
        """, client.appId()))
      if (row.get("open_id") instanceof String id && row.get("display_name") instanceof String name) names.put(id, name);
    var people = new HashSet<String>();
    participants(instance, people);
    try { names.putAll(client.userNames(people)); } catch (ApiException ignored) { }
    return FeishuSalesApprovalFlow.build(mapper, instance, names, task -> {
      var preview = client.previewAfter(current.path("instanceCode").asText(), task.path("id").asText(), task.path("open_id").asText());
      if (preview == null || !preview.isArray()) return preview;
      var future = new HashSet<String>();
      for (var node : preview) for (var id : node.path("user_id_list")) future.add(id.asText());
      try { names.putAll(client.userNames(future)); } catch (ApiException ignored) { }
      return preview;
    });
  }

  @Scheduled(initialDelay = 30000, fixedDelay = 60000)
  void poll() {
    if (!client.identityReady()) return;
    for (var row : db.rows("""
        SELECT order_id FROM jst_shipments
        WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.environment'))=?
          AND (JSON_UNQUOTE(JSON_EXTRACT(payload,'$.externalApproval.status')) IN ('QUEUED','SUBMITTING','UNKNOWN','PENDING')
            OR (JSON_UNQUOTE(JSON_EXTRACT(payload,'$.externalApproval.status'))='APPROVED'
              AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.externalApproval.applicationStatus')) IN ('PENDING','APPLY_BLOCKED')))
        ORDER BY updated_at,order_id LIMIT 10
        """, environment)) {
      String orderId = row.get("order_id").toString();
      try { synchronize(orderId); }
      catch (RuntimeException failure) {
        try {
          tx.executeWithoutResult(s -> {
            db.lockState();
            var shipment = record(orderId, true);
            var current = approval(shipment);
            if (current != null && blocksNewRequest(current)) {
              current.put("message", failure instanceof ApiException ? failure.getMessage() : "变更审批同步暂未完成，已保留原申请，稍后继续核对");
              persist(shipment, current);
            }
          });
        } catch (RuntimeException ignored) { }
        LOG.warn("External Feishu approval sync deferred for {} ({})", orderId, failure.getClass().getSimpleName());
      }
    }
  }

  private ObjectNode requireOriginalApproval(String orderId, Actor actor, String openId) {
    var rows = db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=?", orderId);
    require(rows.size() == 1, "原订单飞书审批记录缺失，不能发起变更审批");
    var original = (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
    require("APPROVED".equals(original.path("status").asText()) && !original.path("instanceCode").asText().isBlank(), "原订单飞书审批尚未通过，不能发起变更审批");
    if (actor != null) require(actor.permissions().contains("order.approve") || openId.equals(original.path("openId").asText()),
        "仅原订单发起人或有订单审批权限的人员可提交变更审批");
    return original;
  }

  private void requireFrozenCurrent(ObjectNode shipment, ObjectNode frozen, JsonNode state) {
    require(frozen.path("changeId").equals(shipment.path("externalDifference").path("id"))
        && frozen.path("fingerprint").equals(shipment.path("externalDifference").path("fingerprint")), "聚水潭变更内容已变化，请重新核对后发起审批");
    var original = requireOriginalApproval(frozen.path("orderId").asText(), null, "");
    require(original.path("instanceCode").equals(frozen.path("originalApprovalSnapshot").path("instanceCode"))
        && original.path("uuid").equals(frozen.path("originalApprovalSnapshot").path("uuid")), "原订单审批已变化，不能继续旧变更审批");
    requireNoReceiptApproval(frozen.path("orderId").asText());
    var currentOrder = order(state, frozen.path("orderId").asText());
    var originalOrder = frozen.path("originalOrderSnapshot");
    require(originalOrder.isObject(), "原订单快照缺失，请重新核对");
    var left = (ObjectNode) currentOrder.deepCopy();
    var right = (ObjectNode) originalOrder.deepCopy();
    left.remove("updated"); right.remove("updated");
    require(left.equals(right), "CRM订单或已收金额已变化，请重新核对变更审批");
    var candidate = ExternalCreditChange.candidate(mapper, shipment, state, environment);
    var frozenCandidate = (ObjectNode) frozen.path("effectiveOrder").deepCopy();
    candidate.remove("updated"); frozenCandidate.remove("updated");
    require(candidate.equals(frozenCandidate), "变更执行内容已变化，请重新核对后发起审批");
  }

  private void requireNoReceiptApproval(String orderId) {
    for (var row : db.rows("""
        SELECT payload FROM feishu_receipt_approvals
        WHERE status IN ('QUEUED','SUBMITTING','UNKNOWN','PENDING')
          OR (status='APPROVED' AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.booked')),'false')<>'true')
        """))
      for (var allocation : db.parse(row.get("payload").toString()).path("allocations"))
        require(!orderId.equals(allocation.path("orderId").asText()), "订单正在收款审批或入账中，请先完成原收款审批再提交变更");
  }

  private ObjectNode formOptions(JsonNode definition) {
    var result = mapper.createObjectNode();
    JsonNode widgets = definition.path("form");
    if (widgets.isTextual()) widgets = db.parse(widgets.asText());
    collectOptions(widgets, result);
    return result;
  }

  private void collectOptions(JsonNode widgets, ObjectNode result) {
    for (var widget : widgets) {
      if ("radioV2".equals(widget.path("type").asText())) {
        var options = result.putObject(widget.path("id").asText());
        for (var option : widget.path("option"))
          options.put(option.path("value").asText(option.path("key").asText()), option.path("text").asText());
      }
      if (widget.path("children").isArray()) collectOptions(widget.path("children"), result);
    }
  }

  /** Feishu enriches widgets with name/ext and expands radio labels; those are presentation only. */
  private boolean formMatches(JsonNode frozen, JsonNode remote) {
    try {
      if (remote.isTextual()) remote = db.parse(remote.asText());
      return widgetsMatch(frozen.path("form"), remote, frozen.path("formOptions"));
    } catch (RuntimeException invalid) { return false; }
  }

  private boolean widgetsMatch(JsonNode expected, JsonNode actual, JsonNode options) {
    if (!expected.isArray() || !actual.isArray()) return false;
    Map<String, JsonNode> widgets = new HashMap<>();
    for (var widget : actual) {
      String id = widget.path("id").asText();
      if (id.isBlank() || widgets.put(id, widget) != null) return false;
    }
    Set<String> expectedIds = new HashSet<>();
    for (var value : expected) {
      String id = value.path("id").asText();
      if (id.isBlank() || !expectedIds.add(id)) return false;
      var counterpart = widgets.get(id);
      if (counterpart == null || !value.path("type").equals(counterpart.path("type"))) return false;
      String type = value.path("type").asText();
      if ("fieldList".equals(type)) {
        var left = value.path("value"); var right = counterpart.path("value");
        if (!left.isArray() || !right.isArray() || left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) if (!widgetsMatch(left.get(i), right.get(i), options)) return false;
      } else if ("number".equals(type) || "amount".equals(type)) {
        if (new BigDecimal(value.path("value").asText()).compareTo(new BigDecimal(counterpart.path("value").asText())) != 0) return false;
        if ("amount".equals(type)) {
          String currency = counterpart.path("currency").asText(counterpart.path("ext").path("currency").asText());
          if (!value.path("currency").asText("CNY").equals(currency)) return false;
        }
      } else if ("radioV2".equals(type)) {
        String selected = value.path("value").asText();
        String returned = counterpart.path("option").path("key").asText();
        if (returned.isBlank()) returned = counterpart.path("option").path("value").asText();
        if (returned.isBlank()) {
          returned = counterpart.path("value").asText();
          if (!selected.equals(returned)) {
            var choices = options.path(id);
            if (!choices.path(selected).isTextual() || !choices.path(selected).asText().equals(returned)) return false;
            int matches = 0;
            for (var label : choices) if (returned.equals(label.asText())) matches++;
            if (matches != 1) return false;
            returned = selected;
          }
        }
        if (!selected.equals(returned)) return false;
        String displayed = counterpart.path("value").asText();
        if (!selected.equals(displayed) && !options.path(id).path(selected).asText().equals(displayed)) return false;
      } else if ("contact".equals(type) && value.has("open_ids")) {
        var returned = counterpart.has("open_ids") ? counterpart.path("open_ids") : counterpart.path("value");
        if (!returned.isArray()) return false;
        var identities = mapper.createArrayNode();
        for (var member : returned) identities.add(member.isTextual() ? member.asText() : member.path("open_id").asText());
        if (!value.path("open_ids").equals(identities)) return false;
      } else if (!value.path("value").equals(counterpart.path("value"))) return false;
    }
    for (var entry : widgets.entrySet()) if (!expectedIds.contains(entry.getKey())) {
      var widget = entry.getValue();
      String type = widget.path("type").asText();
      if (!Set.of("text", "description").contains(type) && !emptyValue(widget.path("value"))) return false;
    }
    return true;
  }

  private static boolean emptyValue(JsonNode value) {
    return value.isMissingNode() || value.isNull() || (value.isTextual() && value.asText().isBlank())
        || ((value.isArray() || value.isObject()) && value.isEmpty());
  }

  private String actorOpenId(Actor actor) {
    require(client.identityReady(), "飞书审批应用尚未配置完成");
    var rows = db.rows("""
        SELECT DISTINCT i.open_id FROM feishu_identities i
        JOIN user_profiles p ON p.name=i.user_name
        WHERE i.app_id=? AND i.user_name=? AND p.status='启用'
        """, client.appId(), actor.name());
    require(rows.size() == 1 && rows.getFirst().get("open_id") instanceof String
        && !rows.getFirst().get("open_id").toString().isBlank(), "当前用户尚未唯一绑定启用的飞书账号");
    return rows.getFirst().get("open_id").toString();
  }

  private String ownerOpenId(JsonNode order, JsonNode definition) {
    if (!FeishuSalesApprovalForm.requiresOwnerIdentity(mapper, definition)) return "";
    String owner = order.path("owner").asText().strip();
    var rows = db.rows("""
        SELECT DISTINCT i.open_id FROM feishu_identities i
        JOIN user_profiles p ON p.name=i.user_name
        WHERE i.app_id=? AND p.status='启用' AND (i.user_name=? OR p.display_name=?)
        """, client.appId(), owner, owner);
    require(rows.size() == 1 && rows.getFirst().get("open_id") instanceof String
        && !rows.getFirst().get("open_id").toString().isBlank(), "签单人尚未唯一绑定启用的飞书账号");
    return rows.getFirst().get("open_id").toString();
  }

  private void verifyInstance(JsonNode frozen, JsonNode instance, boolean recovered) {
    require(!instance.path("instance_code").asText().isBlank()
        && (recovered || frozen.path("instanceCode").asText().equals(instance.path("instance_code").asText()))
        && !frozen.path("approvalCode").asText().isBlank() && frozen.path("approvalCode").equals(instance.path("approval_code"))
        && !frozen.path("uuid").asText().isBlank() && frozen.path("uuid").asText().equalsIgnoreCase(instance.path("uuid").asText())
        && !frozen.path("openId").asText().isBlank() && frozen.path("openId").equals(instance.path("open_id")),
        "飞书变更审批实例、模板、UUID或发起人与原申请不匹配");
  }

  private ObjectNode record(String orderId, boolean lock) {
    var record = jst.externalApprovalRecord(orderId, lock);
    require(record != null, "该订单尚未提交聚水潭");
    require(environment.equals(record.path("environment").asText()), "当前环境与订单绑定环境不一致");
    return record;
  }

  private static ObjectNode approval(JsonNode shipment) {
    return shipment.path("externalApproval").isObject() ? (ObjectNode) shipment.path("externalApproval") : null;
  }

  private ObjectNode order(JsonNode state, String id) {
    for (var order : state.path("orders"))
      if (id.equals(order.path("id").asText()) && !order.hasNonNull("deletedAt")) return (ObjectNode) order;
    throw new ApiException(404, "未找到原订单");
  }

  private static void requireDifference(JsonNode shipment, JsonNode input) {
    var diff = shipment.path("externalDifference");
    require(diff.isObject() && diff.path("id").equals(input.path("id")) && diff.path("fingerprint").equals(input.path("fingerprint"))
        && shipment.path("editVersion").equals(input.path("version")), "聚水潭内容或进度已变化，请刷新后重新核对");
  }

  private static void requireVersion(JsonNode previous, JsonNode input) {
    require(previous.path("id").asText().equals(input.path("originalVersion").asText()), "原审批版本已变化，请刷新后重试");
  }

  private static void requireMayReuse(JsonNode previous, Actor actor, String openId) {
    require(actor.permissions().contains("order.approve") || openId.equals(previous.path("openId").asText()), "该变更审批由其他人员发起，请同步原申请或由有审批权限人员处理");
  }

  private static boolean sameChange(JsonNode previous, JsonNode input) {
    return previous.path("changeId").equals(input.path("id")) && previous.path("fingerprint").equals(input.path("fingerprint"));
  }

  private static boolean sameApplication(JsonNode current, JsonNode expected) {
    return current.path("id").equals(expected.path("id")) && current.path("uuid").equals(expected.path("uuid"));
  }

  private static boolean unappliedApproved(JsonNode approval) {
    return approval != null && "APPROVED".equals(approval.path("status").asText()) && !"APPLIED".equals(approval.path("applicationStatus").asText());
  }

  private static boolean blocksNewRequest(JsonNode approval) {
    return ACTIVE.contains(approval.path("status").asText())
        || (unappliedApproved(approval) && !"STALE".equals(approval.path("applicationStatus").asText()));
  }

  private static boolean expired(JsonNode approval) { return approval.path("leaseUntil").asLong() <= System.currentTimeMillis(); }

  private void persist(ObjectNode shipment, ObjectNode approval) {
    approval.put("updatedAt", CrmRepository.now());
    shipment.set("externalApproval", approval);
    jst.storeExternalApproval(shipment);
  }

  private void markUnknown(String orderId, JsonNode expected, String message) {
    tx.executeWithoutResult(s -> {
      db.lockState();
      var shipment = record(orderId, true);
      var current = approval(shipment);
      if (current == null || !sameApplication(current, expected)
          || !("UNKNOWN".equals(current.path("status").asText()) || ("SUBMITTING".equals(current.path("status").asText()) && expired(current)))) return;
      current.put("status", "UNKNOWN").put("message", message).remove(List.of("attempt", "leaseUntil"));
      persist(shipment, current);
    });
  }

  private void markStale(String orderId, JsonNode expected, String message) {
    tx.executeWithoutResult(s -> {
      db.lockState();
      var shipment = record(orderId, true);
      var current = approval(shipment);
      if (current == null || !sameApplication(current, expected) || !"QUEUED".equals(current.path("status").asText())) return;
      current.put("status", "STALE").put("applicationStatus", "STALE").put("message", message);
      persist(shipment, current);
    });
  }

  private ObjectNode audit(JsonNode approval) {
    var detail = mapper.createObjectNode().put("type", "JST_EXTERNAL_CHANGE_APPROVAL").put("source", "FEISHU_APPROVAL");
    for (String field : List.of("id", "orderId", "changeId", "fingerprint", "status", "applicationStatus", "requestedBy", "reason", "instanceCode"))
      if (approval.has(field)) detail.set(field, approval.path(field).deepCopy());
    return detail;
  }

  private static void participants(JsonNode node, Set<String> people) {
    if (node.isObject()) {
      if (!node.path("open_id").asText().isBlank()) people.add(node.path("open_id").asText());
      node.elements().forEachRemaining(child -> participants(child, people));
    } else if (node.isArray()) node.forEach(child -> participants(child, people));
  }
}
