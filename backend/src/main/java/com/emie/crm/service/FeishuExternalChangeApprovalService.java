package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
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
  private final AuthService auth;
  private final OrderScopeService scopes;
  private final FeishuChangeVerification verification;
  private final JushuitanService jst;
  private final FeishuApprovalClient client;
  private final ObjectMapper mapper;
  private final TransactionTemplate tx;
  private final AsyncTaskExecutor executor;
  private final String environment;

  public FeishuExternalChangeApprovalService(CrmRepository db, JushuitanService jst,
      FeishuApprovalClient client, ObjectMapper mapper, PlatformTransactionManager manager,
      @Qualifier("applicationTaskExecutor") AsyncTaskExecutor executor,
      @Value("${CRM_JST_ENV:sandbox}") String environment, AuthService auth, OrderScopeService scopes) {
    this.db = db;
    this.auth = auth;
    this.scopes = scopes;
    this.verification = new FeishuChangeVerification(db, client, mapper);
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
    jst.requireShipmentAccess(orderId, actor);
    require(input.path("confirmed").isBoolean() && input.path("confirmed").asBoolean(),
        "请原提交人或管理员核对变更并确认发起飞书审批");
    require(client.identityReady(), "飞书审批应用尚未配置完成");
    String openId = OrderSubmitter.requireOpenId(db, client.appId(), orderId, actor);
    require(client.ready("销售订单"), "销售订单飞书审批尚未配置完成");
    String reason = input.path("reason").asText().strip();
    require(!reason.isBlank() && reason.length() <= 200, "请填写本次变更原因（不超过200字）");
    require(!input.path("id").asText().isBlank() && !input.path("fingerprint").asText().isBlank(), "变更编号或版本缺失，请刷新后重试");
    var initial = record(orderId, false);
    requireOriginalApproval(orderId);
    require(!JushuitanConfirmation.applies(initial), "聚水潭已变更商品或金额，请由原提交人或管理员直接核对，无需提交飞书审批");
    var previous = approval(initial);
    if (previous != null && blocksNewRequest(previous)) {
      requireMayReuse(previous, actor, openId);
      require(sameChange(previous, input), "原变更审批尚未结束，请先同步原审批结果");
      if (input.path("retryOriginal").asBoolean()) {
        requireVersion(previous, input);
        return sync(orderId, actor);
      }
      return response(initial, actor);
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
        JushuitanOrderAccess.requireOrder(state, orderId, actor);
        JushuitanOrderAccess.requireShipment(current, actor);
        var original = approval(current);
        require(original != null && previous.path("id").equals(original.path("id"))
            && "FAILED".equals(original.path("status").asText()), "变更审批状态已变化，请刷新后重试");
        requireMayReuse(original, actor, openId);
        require(reason.equals(original.path("reason").asText()), "重试原申请须保留原变更原因");
        requireConfirmedRequester(state, current, original);
        requireFrozenCurrent(current, original, state);
        original.put("status", "QUEUED").remove("message");
        persist(current, original);
        db.audit(actor.name(), "重试聚水潭变更审批：" + orderId, OrderChangeAudit.details(original,"RETRY"));
      });
      dispatch(orderId);
      return response(record(orderId, false), actor);
    }
    if (previous != null && sameChange(previous, input) && finished(previous))
      return response(initial, actor);
    if (previous != null && !finished(previous)) {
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
      JushuitanOrderAccess.requireOrder(state, orderId, actor);
      JushuitanOrderAccess.requireShipment(shipment, actor);
      var current = approval(shipment);
      if (current != null && blocksNewRequest(current)) {
        requireMayReuse(current, actor, openId);
        require(sameChange(current, input), "原变更审批尚未结束，请先同步原审批结果");
        return false;
      }
      require(previous == null ? current == null : current != null && previous.path("id").equals(current.path("id")),
          "变更审批状态已变化，请刷新后重试");
      var originalApproval = requireOriginalApproval(orderId);
      requireDifference(shipment, input);
      require(!JushuitanConfirmation.merchandiseChange(shipment), "聚水潭已变更商品或金额，请由原提交人或管理员直接核对，无需提交飞书审批");
      requireNoReceiptApproval(orderId);
      var proposal = ExternalCreditChange.proposal(mapper, shipment, state, environment);
      var candidate = proposal.effective();
      var order = order(state, orderId);
      String ownerOpenId = verification.ownerOpenId(order, definition);
      var change = (ObjectNode) shipment.path("externalDifference").deepCopy();
      change.put("reason", reason).put("approvalMode", proposal.mode());
      var beforeOrder = change.path("beforeOrder").isObject() ? change.path("beforeOrder")
          : shipment.path("effectiveOrder").isObject() ? shipment.path("effectiveOrder") : order;
      queue(shipment, current, state, order, originalApproval, actor, openId, code, definition,
          change, beforeOrder, candidate, ownerOpenId, null);
      return true;
    });
    if (Boolean.TRUE.equals(queued)) dispatch(orderId);
    return response(record(orderId, false), actor);
  }

  private void queue(ObjectNode shipment, ObjectNode current, JsonNode state, ObjectNode order, ObjectNode originalApproval,
      Actor actor, String openId, String code, JsonNode definition, ObjectNode change, JsonNode beforeOrder,
      ObjectNode candidate, String ownerOpenId, ObjectNode action) {
    String orderId = order.path("id").asText();
    String reason = change.path("reason").asText();
    boolean orderEdit = CreditOrderEdit.requested(change);
    var confirmation = verification.requireConfirmation(order, actor, orderEdit || editableShipment(action));
    require(confirmation.openId().equals(openId), "变更发起人的飞书账号已变化，请重新核对");
    var form = orderEdit
        ? FeishuSalesApprovalForm.buildOrderEdit(mapper, definition, beforeOrder, candidate, state.path("products"),
            reason, ownerOpenId, true)
        : FeishuSalesApprovalForm.buildExternalChange(mapper, definition, beforeOrder,
            candidate, state.path("products"), change, ownerOpenId);
    var next = mapper.createObjectNode().put("id", "EXA-" + UUID.randomUUID()).put("orderId", orderId)
        .put("changeId", change.path("id").asText()).put("fingerprint", change.path("fingerprint").asText())
        .put("baselineEditVersion", shipment.path("editVersion").asText()).put("approvalMode", change.path("approvalMode").asText())
        .put("approvalCode", code).put("openId", openId).put("uuid", UUID.randomUUID().toString())
        .put("status", "QUEUED").put("applicationStatus", "PENDING").put("requestedBy", actor.name())
        .put("confirmed", true).put("signerName", FeishuChangeVerification.signerName(order))
        .put("reason", reason).put("createdAt", CrmRepository.now());
    next.put("confirmedAs", confirmation.confirmedAs());
    if (action != null) {
      next.set("action", action.deepCopy());
      next.set("actionLabel", change.path("actionLabel"));
    }
    next.set("beforeOrder", beforeOrder.deepCopy());
    next.set("effectiveOrder", candidate.deepCopy());
    next.set("originalOrderSnapshot", order.deepCopy());
    next.set("paidSnapshot", order.path("paid").deepCopy());
    next.set("originalApprovalSnapshot", originalApproval.deepCopy());
    next.set("form", form.deepCopy());
    next.set("formOptions", verification.formOptions(definition));
    if (current != null) shipment.withArray("externalApprovalHistory").add(current.deepCopy());
    OrderChangeAudit.capture(db, actor, order, next, change, state.path("products"));
    persist(shipment, next);
    String label = orderEdit ? "发起账期订单修改审批：" : action == null ? "发起聚水潭订单变更飞书审批：" : "发起CRM发货变更飞书审批：";
    db.audit(actor.name(), label + OrderNumbers.display(order), OrderChangeAudit.details(next,"REQUESTED"));
  }

  /** A CRM shipping change is approved before any ERP mutation. Execution is a separate, explicit action. */
  public JsonNode submitShipment(String orderId, JsonNode input, Actor actor) {
    return submitCrmChange(orderId, input, actor, false);
  }

  public JsonNode submitOrderEdit(String orderId, JsonNode input, Actor actor) {
    return submitCrmChange(orderId, input, actor, true);
  }

  private JsonNode submitCrmChange(String orderId, JsonNode input, Actor actor, boolean orderEdit) {
    actor.require("business.read");
    actor.require("business.write");
    jst.requireShipmentAccess(orderId, actor);
    require(input.path("confirmed").isBoolean() && input.path("confirmed").asBoolean(),
        "请本人核对变更并确认发起飞书审批");
    String openId = verification.requireConfirmation(order(db.state(false), orderId), actor,
        orderEdit || editableShipment(input)).openId();
    require(client.ready("销售订单"), "销售订单飞书审批尚未配置完成");
    requireOriginalApproval(orderId);
    require(!input.path("reason").asText().isBlank() && input.path("reason").asText().strip().length() <= 200,
        "请填写本次变更原因（不超过200字）");
    require(!input.path("version").asText().isBlank(), "请刷新发货详情后重试");
    if (orderEdit) {
      CreditOrderEdit.validateInput(input);
      jst.syncNativeModification(orderId);
    } else jst.sync(orderId);
    String code = client.approvalCode("销售订单");
    var definition = client.definition(code);
    boolean start = Boolean.TRUE.equals(tx.execute(s -> {
      var state = db.state(true);
      var shipment = record(orderId, true);
      JushuitanOrderAccess.requireOrder(state, orderId, actor);
      JushuitanOrderAccess.requireShipment(shipment, actor);
      var original = requireOriginalApproval(orderId);
      var order = order(state, orderId);
      var proposal = orderEdit
          ? CreditOrderEdit.build(mapper, state, shipment, input, environment, original)
          : ShipmentChangeProposal.build(mapper, state, shipment, input, environment);
      if (!orderEdit && "AMEND".equals(input.path("kind").asText())) {
        require(proposal.action().path("warehouseId").asLong()!=shipment.at("/request/wms_co_id").asLong()
            && CreditOrderEdit.termsMatch(proposal.beforeOrder(),proposal.effective()),
            "发货审批仅支持原商品换仓。修改商品或金额请由原提交人或管理员在修改订单中确认");
      }
      var current = approval(shipment);
      if (current != null && (blocksNewRequest(current) ||
          ("AUTHORIZED".equals(current.path("applicationStatus").asText())
              && shipment.path("editVersion").equals(current.path("baselineEditVersion"))))) {
        requireMayReuse(current, actor, openId);
        require(current.path("approvalMode").equals(proposal.change().path("approvalMode"))
            && sameChange(current, proposal.change()), "已有变更申请，请先同步审批或执行已批准的变更");
        return false;
      }
      if (current != null) requireVersion(current, input);
      else require(input.path("originalVersion").asText("").isBlank(), "发货变更审批记录已变化，请重新打开");
      requireNoReceiptApproval(orderId);
      queue(shipment, current, state, order, original, actor, openId, code, definition, proposal.change(),
          proposal.beforeOrder(), proposal.effective(), verification.ownerOpenId(order, definition), proposal.action());
      return true;
    }));
    if (start) dispatch(orderId);
    return response(record(orderId, false), actor);
  }

  public JsonNode executeShipment(String orderId, JsonNode input, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    actor.require("order.approve");
    jst.requireShipmentAccess(orderId, actor);
    var initial = approval(record(orderId, false));
    require(initial != null && shipmentAction(initial) && initial.path("id").equals(input.path("approvalId")),
        "请核对已通过的发货变更审批");
    if ("APPLIED".equals(initial.path("applicationStatus").asText())) return response(record(orderId, false), actor);
    require("AUTHORIZED".equals(initial.path("applicationStatus").asText()), "须先通过发货变更审批");
    jst.sync(orderId);
    var shipment = record(orderId, false);
    var current = approval(shipment);
    require(current != null && sameApplication(current, initial), "变更审批已更新，请重新打开");
    requireFrozenCurrent(shipment, current, db.state(false));
    // The browser supplies only the approval ID. The frozen action is checked again under lock before use.
    var action = current.path("action");
    return "AMEND".equals(action.path("kind").asText()) ? jst.amend(orderId, action, actor) : jst.change(orderId, action, actor);
  }

  private static boolean editableShipment(JsonNode action) {
    return action != null && Set.of("ADDRESS", "REMARK", "AMEND").contains(action.path("kind").asText());
  }

  private static boolean shipmentAction(JsonNode approval) {
    return "SHIPMENT_ACTION".equals(approval.path("approvalMode").asText());
  }

  private JsonNode response(ObjectNode record, Actor actor) {
    var result = jst.externalApprovalPublic(record);
    return jst.shipmentResponse(result, actor);
  }

  public JsonNode sync(String orderId, Actor actor) {
    actor.require("business.read");
    jst.requireShipmentAccess(orderId, actor);
    synchronize(orderId);
    return response(record(orderId, false), actor);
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
        verification.verifyInstance(current, instance, true);
        acceptInstance(orderId, current, instance);
      } catch (FeishuApprovalClient.NotFound notFound) {
        // A missing lookup after an uncertain create is not proof that create failed.
        markUnknown(orderId, current, "飞书尚未返回原审批，保留原UUID继续核对，不会新建重复审批");
      }
    } else if ("PENDING".equals(status) || unappliedApproved(current)) {
      var instance = client.instance(current.path("instanceCode").asText());
      verification.verifyInstance(current, instance, false);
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
    if (CreditOrderEdit.requested(prior)) jst.syncNativeModification(orderId);
    else jst.sync(orderId);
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
        requireConfirmedRequester(state, shipment, current);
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
      if ("FAILED".equals(status) || "UNKNOWN".equals(status)) auditDelivery(current,status);
    });
  }

  private void acceptInstance(String orderId, JsonNode expected, JsonNode instance) {
    tx.executeWithoutResult(s -> {
      db.lockState();
      var shipment = record(orderId, true);
      var current = approval(shipment);
      if (current == null || !sameApplication(current, expected) || finished(current)) return;
      String status = instance.path("status").asText();
      require("PENDING".equals(status) || TERMINAL.contains(status), "飞书返回了未知审批状态，请稍后核对");
      // A second concurrent older response may not roll a known terminal decision back.
      if (TERMINAL.contains(current.path("status").asText()) && !current.path("status").asText().equals(status)) return;
      verification.verifyInstance(current, instance, current.path("instanceCode").asText().isBlank());
      boolean newDecision = TERMINAL.contains(status) && !current.path("status").asText().equals(status);
      current.put("instanceCode", instance.path("instance_code").asText()).put("status", status);
      current.remove(List.of("attempt", "leaseUntil", "message"));
      if (TERMINAL.contains(status) && !current.hasNonNull("decidedAt")) current.put("decidedAt", CrmRepository.now());
      if (TERMINAL.contains(status) && !"APPROVED".equals(status)) current.put("applicationStatus", "NOT_APPLICABLE");
      if ("APPROVED".equals(status)) {
        boolean verified = verification.formMatches(current, instance.path("form"));
        current.put("formVerified", verified);
        if (!verified) current.put("applicationStatus", "APPLY_BLOCKED")
            .put("applicationMessage", "飞书审批返回的表单与冻结变更申请不一致或缺失，未更新订单及应收，请核对原申请");
        else if (!"STALE".equals(current.path("applicationStatus").asText())) {
          current.put("applicationStatus", "PENDING");
          current.remove("applicationMessage");
        }
      }
      if (newDecision) {
        db.audit("飞书审批", "聚水潭订单变更审批结果：" + status + " / " + orderId, OrderChangeAudit.details(current,"DECISION"));
        if ("APPLY_BLOCKED".equals(current.path("applicationStatus").asText())) current.put("lastAuditedBlock","APPLY_BLOCKED");
      } else if ("APPLY_BLOCKED".equals(current.path("applicationStatus").asText())) auditBlocked(current);
      persist(shipment, current);
    });
  }

  private void applyApproved(String orderId, ObjectNode expected) {
    if ("STALE".equals(expected.path("applicationStatus").asText()) || !expected.path("formVerified").asBoolean()) return;
    // An approval can only authorize the exact ERP observation that was reviewed.
    boolean orderEdit = CreditOrderEdit.requested(expected);
    if (orderEdit) jst.syncNativeModification(orderId);
    else jst.sync(orderId);
    try {
      tx.executeWithoutResult(s -> {
        var state = db.state(true);
        var shipment = record(orderId, true);
        var current = approval(shipment);
        if (current == null || !sameApplication(current, expected) || !unappliedApproved(current) || !current.path("formVerified").asBoolean()) return;
        if (orderEdit || current.hasNonNull("confirmedAs")) {
          requireConfirmedRequester(state, shipment, current);
          require(current.path("approvalCode").asText().equals(client.approvalCode("销售订单")), "审批模板已变化，请重新核对");
        }
        if (shipmentAction(current)) {
          requireFrozenCurrent(shipment, current, state);
          current.put("applicationStatus", "AUTHORIZED").put("reviewedAt", CrmRepository.now())
              .put("applicationMessage", "飞书已通过，请在发货详情核对后执行本次变更");
          persist(shipment, current);
          db.audit("飞书审批", "CRM发货变更已批准，待执行：" + orderId, OrderChangeAudit.details(current,"APPLICATION"));
        } else jst.applyApprovedExternalChange(orderId, current);
      });
    } catch (ApiException blocked) {
      tx.executeWithoutResult(s -> {
        var state = db.state(true);
        var shipment = record(orderId, true);
        var current = approval(shipment);
        if (current == null || !sameApplication(current, expected) || !unappliedApproved(current)) return;
        boolean stale = orderEdit ? CreditOrderEdit.stale(shipment, current) : shipmentAction(current)
            ? !current.path("baselineEditVersion").equals(shipment.path("editVersion"))
            : !current.path("fingerprint").equals(shipment.path("externalDifference").path("fingerprint"))
                || !current.path("changeId").equals(shipment.path("externalDifference").path("id"));
        if (!stale) {
          try {
            var actualOrder = order(state, orderId).deepCopy();
            var frozenOrder = (ObjectNode) current.path("originalOrderSnapshot").deepCopy();
            actualOrder.remove("updated"); frozenOrder.remove("updated");
            stale = !FeishuChangeVerification.sameFields(actualOrder, frozenOrder);
            if (!stale && !orderEdit && !shipmentAction(current) && shipment.path("externalReadVerified").asBoolean() && !shipment.has("syncError")
                && !shipment.path("busy").asBoolean()) {
              var proposal = ExternalCreditChange.proposal(mapper, shipment, state, environment);
              stale = !proposal.mode().equals(current.path("approvalMode").asText("EXECUTION"))
                  || !ApprovedCreditExecution.executionHash(proposal.effective())
                      .equals(ApprovedCreditExecution.executionHash(current.path("effectiveOrder")));
            }
            var original = requireOriginalApproval(orderId);
            stale |= !original.path("instanceCode").equals(current.path("originalApprovalSnapshot").path("instanceCode"))
                || !original.path("uuid").equals(current.path("originalApprovalSnapshot").path("uuid"));
          } catch (ApiException missingOriginal) { stale = true; }
        }
        current.put("applicationStatus", stale ? "STALE" : "APPLY_BLOCKED").put("applicationMessage", blocked.getMessage());
        auditBlocked(current);
        persist(shipment, current);
      });
    }
  }

  public ObjectNode flow(String orderId, Actor actor) {
    actor.require("business.read");
    jst.requireShipmentAccess(orderId, actor);
    var current = approval(record(orderId, false));
    return verification.flow(current);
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

  private ObjectNode requireOriginalApproval(String orderId) {
    var rows = db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=?", orderId);
    require(rows.size() == 1, "原订单飞书审批记录缺失，不能发起变更审批");
    var original = (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
    require(orderId.equals(original.path("orderId").asText()) && !original.path("uuid").asText().isBlank()
        && "APPROVED".equals(original.path("status").asText()) && !original.path("instanceCode").asText().isBlank(), "原订单飞书审批尚未通过，不能发起变更审批");
    require(!original.hasNonNull("nativeModificationPending") && !original.hasNonNull("cancelRequestedBy"), "原订单有未完成的修改或撤回，请先处理");
    return original;
  }

  private void requireConfirmedRequester(JsonNode state, JsonNode shipment, JsonNode frozen) {
    require(frozen.path("confirmed").isBoolean() && frozen.path("confirmed").asBoolean(),
        "原申请没有本人确认记录，请重新核对并提交");
    String id = frozen.path("orderId").asText();
    var actor = verification.requester(frozen.path("requestedBy").asText(), auth, scopes);
    actor.require("business.read");
    actor.require("business.write");
    JushuitanOrderAccess.requireOrder(state, id, actor);
    JushuitanOrderAccess.requireShipment(shipment, actor);
    verification.verifyConfirmation(order(state, id), actor, frozen, CreditOrderEdit.requested(frozen)
        || (shipmentAction(frozen) && editableShipment(frozen.path("action"))));
  }

  private void requireFrozenCurrent(ObjectNode shipment, ObjectNode frozen, JsonNode state) {
    boolean orderEdit = CreditOrderEdit.requested(frozen);
    if (!shipmentAction(frozen) && !orderEdit) require(frozen.path("changeId").equals(shipment.path("externalDifference").path("id"))
        && frozen.path("fingerprint").equals(shipment.path("externalDifference").path("fingerprint")), "聚水潭变更内容已变化，请重新核对后发起审批");
    var original = requireOriginalApproval(frozen.path("orderId").asText());
    require(original.path("instanceCode").equals(frozen.path("originalApprovalSnapshot").path("instanceCode"))
        && original.path("uuid").equals(frozen.path("originalApprovalSnapshot").path("uuid")), "原订单审批已变化，不能继续旧变更审批");
    requireNoReceiptApproval(frozen.path("orderId").asText());
    var currentOrder = order(state, frozen.path("orderId").asText());
    var originalOrder = frozen.path("originalOrderSnapshot");
    require(originalOrder.isObject(), "原订单快照缺失，请重新核对");
    var left = (ObjectNode) currentOrder.deepCopy();
    var right = (ObjectNode) originalOrder.deepCopy();
    left.remove("updated"); right.remove("updated");
    require(FeishuChangeVerification.sameFields(left, right), "CRM订单或已收金额已变化，请重新核对变更审批");
    if (shipmentAction(frozen) || orderEdit) {
      var action = orderEdit
          ? CreditOrderEdit.build(mapper, state, shipment, frozen.path("action"), environment, original)
          : ShipmentChangeProposal.build(mapper, state, shipment, frozen.path("action"), environment);
      require(sameChange(frozen, action.change()) && FeishuChangeVerification.sameFields(action.action(), frozen.path("action"))
          && ApprovedCreditExecution.executionHash(action.effective()).equals(ApprovedCreditExecution.executionHash(frozen.path("effectiveOrder"))),
          "发货信息或执行内容已变化，请核对后重新提交");
      return;
    }
    var proposal = ExternalCreditChange.proposal(mapper, shipment, state, environment);
    require(proposal.mode().equals(frozen.path("approvalMode").asText("EXECUTION")),
        "出库状态已变化，请重新核对变更审批类型");
    var candidate = proposal.effective();
    var frozenCandidate = (ObjectNode) frozen.path("effectiveOrder").deepCopy();
    candidate.remove("updated"); frozenCandidate.remove("updated");
    require(FeishuChangeVerification.sameFields(candidate, frozenCandidate), "变更执行内容已变化，请重新核对后发起审批");
  }

  private void requireNoReceiptApproval(String orderId) {
    FeishuOrderNotesApprovalService.requireNoPending(db, orderId);
    for (var row : db.rows("""
        SELECT payload FROM feishu_receipt_approvals
        WHERE status IN ('QUEUED','SUBMITTING','UNKNOWN','PENDING')
          OR (status='APPROVED' AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.booked')),'false')<>'true')
        """))
      for (var allocation : db.parse(row.get("payload").toString()).path("allocations"))
        require(!orderId.equals(allocation.path("orderId").asText()), "订单正在收款审批或入账中，请先完成原收款审批再提交变更");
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
    require(actor.name().equals(previous.path("requestedBy").asText()) && openId.equals(previous.path("openId").asText()),
        "该变更审批由其他人员发起，请同步原申请进度");
  }

  private static boolean sameChange(JsonNode previous, JsonNode input) {
    return previous.path("changeId").equals(input.path("id")) && previous.path("fingerprint").equals(input.path("fingerprint"));
  }

  private static boolean sameApplication(JsonNode current, JsonNode expected) {
    return current.path("id").equals(expected.path("id")) && current.path("uuid").equals(expected.path("uuid"));
  }

  private static boolean finished(JsonNode approval) {
    return Set.of("APPLIED", "REVIEWED", "AUTHORIZED").contains(approval.path("applicationStatus").asText());
  }

  private static boolean unappliedApproved(JsonNode approval) {
    return approval != null && "APPROVED".equals(approval.path("status").asText()) && !finished(approval);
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
      boolean changed = !"UNKNOWN".equals(current.path("status").asText());
      current.put("status", "UNKNOWN").put("message", message).remove(List.of("attempt", "leaseUntil"));
      persist(shipment, current);
      if (changed) auditDelivery(current,"UNKNOWN");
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
      auditDelivery(current,"STALE");
    });
  }

  private void auditBlocked(ObjectNode approval) {
    String result = approval.path("applicationStatus").asText();
    if (result.equals(approval.path("lastAuditedBlock").asText())) return;
    approval.put("lastAuditedBlock",result);
    db.audit("飞书审批", "聚水潭变更审批通过，尚未生效：" + approval.path("orderId").asText(),
        OrderChangeAudit.details(approval,"APPLICATION"));
  }

  private void auditDelivery(JsonNode approval, String stage) {
    db.audit("系统", "聚水潭订单变更审批提交状态：" + stage + " / " + approval.path("orderId").asText(),
        OrderChangeAudit.details(approval, stage));
  }

}
