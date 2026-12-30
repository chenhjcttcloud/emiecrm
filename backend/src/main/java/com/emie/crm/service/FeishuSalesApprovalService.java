package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;
import static com.emie.crm.service.BusinessService.CANCELED_ORDER;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class FeishuSalesApprovalService {
  private static final Logger LOG = LoggerFactory.getLogger(FeishuSalesApprovalService.class);
  private static final String SELECT = "SELECT payload FROM feishu_order_approvals WHERE order_id=?";
  private static final String SUBMISSION_CHANGED = "飞书审批状态已变化，请刷新订单后重试";
  private static final long SUBMISSION_LEASE_MS = 120000;
  private static final Set<String> SUBMITTABLE = Set.of("草稿", "审批中");
  private static final Set<String> APPROVAL_TYPES = Set.of("销售订单", "海外提货单", "预收款订单");
  private static final Set<String> COMPLETED = Set.of("APPROVED", "REJECTED", "CANCELED", "DELETED");
  private static final Set<String> RESUBMITTABLE = Set.of("FAILED", "REJECTED", "CANCELED", "DELETED");
  private static final Set<String> NO_ACTIVE_APPROVAL = Set.of("QUEUED", "FAILED", "REJECTED", "CANCELED", "DELETED");
  private static final DateTimeFormatter ORDER_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

  private final CrmRepository db;
  private final FeishuApprovalClient client;
  private final ObjectMapper mapper;
  private final TransactionTemplate tx;
  private final BusinessService business;
  private final AsyncTaskExecutor executor;
  private final JushuitanService warehouseDirectory;
  private final OverseasTaxTransferService taxTransfers;
  @Value("${CRM_JST_ENV:sandbox}")
  private String jstEnvironment = "sandbox";
  @Value("${CRM_JST_PREAPPROVAL:false}") private boolean preapproval;
  @Value("${CRM_FEISHU_NATIVE_SYNC_SINCE:}")
  private String nativeSyncSince = "";
  @Value("${CRM_JST_READ_ONLY:false}")
  private boolean jstReadOnly;
  private final Map<String, Readiness> readiness = new java.util.concurrent.ConcurrentHashMap<>();

  public FeishuSalesApprovalService(CrmRepository db, FeishuApprovalClient client, ObjectMapper mapper,
      PlatformTransactionManager manager, BusinessService business,
      @Qualifier("applicationTaskExecutor") AsyncTaskExecutor executor) {
    this(db, client, mapper, manager, business, executor, null);
  }

  public FeishuSalesApprovalService(CrmRepository db, FeishuApprovalClient client, ObjectMapper mapper,
      PlatformTransactionManager manager, BusinessService business,
      @Qualifier("applicationTaskExecutor") AsyncTaskExecutor executor, JushuitanService warehouseDirectory) {
    this(db, client, mapper, manager, business, executor, warehouseDirectory, null);
  }

  @Autowired
  public FeishuSalesApprovalService(CrmRepository db, FeishuApprovalClient client, ObjectMapper mapper,
      PlatformTransactionManager manager, BusinessService business,
      @Qualifier("applicationTaskExecutor") AsyncTaskExecutor executor, JushuitanService warehouseDirectory,
      OverseasTaxTransferService taxTransfers) {
    this.db = db;
    this.client = client;
    this.mapper = mapper;
    this.tx = new TransactionTemplate(manager);
    this.business = business;
    this.executor = executor;
    this.warehouseDirectory = warehouseDirectory;
    this.taxTransfers = taxTransfers;
  }

  public Map<String, Object> config(Actor actor) {
    actor.require("business.read");
    boolean canSubmit = client.identityReady() && actor.permissions().contains("business.write") && !openId(actor).isEmpty();
    var sales = readiness("销售订单");
    var prepayment = readiness("预收款订单");
    Map<String, Object> result = new HashMap<>();
    result.put("required", true);
    result.put("enabled", client.enabled());
    result.put("canSubmit", canSubmit && (sales.ready() || prepayment.ready()));
    result.put("salesEnabled", client.enabled("销售订单"));
    result.put("salesReady", sales.ready());
    result.put("salesCanSubmit", canSubmit && sales.ready());
    result.put("salesMessage", sales.message());
    result.put("salesRecipientRequired", sales.ready() && FeishuSalesApprovalForm.recipientRequired(mapper, sales.definition()));
    result.put("salesDiscountRequired", sales.ready() && FeishuSalesApprovalForm.discountRequired(mapper, sales.definition()));
    result.put("prepaymentEnabled", client.enabled("预收款订单"));
    result.put("prepaymentReady", prepayment.ready());
    result.put("prepaymentCanSubmit", canSubmit && prepayment.ready());
    result.put("prepaymentMessage", prepayment.message());
    boolean receiptForm = prepayment.ready() && FeishuSalesApprovalForm.usesDedicatedPrepaymentForm(mapper, prepayment.definition());
    result.put("prepaymentReceiptForm", receiptForm);
    result.put("prepaymentReceiptCategories", receiptForm ? List.of(FeishuReceiptCategory.SALES_INCOME) : List.of());
    return result;
  }

  private Readiness readiness(String type) {
    if (!client.enabled(type)) return new Readiness(false, type + "飞书审批模板尚未配置", 0, null);
    if (!client.identityReady()) return new Readiness(false, "飞书审批应用尚未配置完成", 0, null);
    var cached = readiness.get(type);
    if (cached != null && cached.expiresAt() > System.currentTimeMillis()) return cached;
    Readiness status;
    try {
      var definition = client.definition(client.approvalCode(type));
      boolean dedicatedPrepayment = FeishuSalesApprovalForm.usesDedicatedPrepaymentForm(mapper, definition);
      if ("预收款订单".equals(type) && dedicatedPrepayment)
        FeishuReceiptCategory.fromDefinition(mapper, definition);
      status = new Readiness(true, "", System.currentTimeMillis() + 60000, definition);
    } catch (ApiException failure) {
      status = new Readiness(false, failure.getMessage(), System.currentTimeMillis() + 60000, null);
    }
    readiness.put(type, status);
    return status;
  }

  public List<ObjectNode> list(Actor actor) {
    actor.require("business.read");
    String openId = actor.permissions().contains("business.write") && client.identityReady() ? openId(actor) : "";
    var orders = new HashMap<String, JsonNode>();
    for (var order : db.state(false).path("orders")) orders.put(order.path("id").asText(), order);
    boolean writer = actor.permissions().contains("business.write");
    return db.rows("SELECT payload FROM feishu_order_approvals ORDER BY order_id").stream()
        .map(row -> db.parse(row.get("payload").toString()))
        .filter(record -> TaxOrderAccess.visible(record.path("orderSnapshot"), actor)
            && TaxOrderAccess.visible(orders.get(record.path("orderId").asText()), actor))
        .map(record -> {
      var result = publicRecord(record);
      var order = orders.get(record.path("orderId").asText());
      boolean stoppable = order != null && !order.hasNonNull("deletedAt") && !JushuitanDocumentService.isSettlement(order)
          && APPROVAL_TYPES.contains(order.path("type").asText()) && BusinessService.canStopFinancially(db, order);
      String status = record.path("status").asText();
      boolean initiator = !openId.isBlank() && openId.equals(record.path("openId").asText());
      result.put("canCancel", writer && stoppable && SUBMITTABLE.contains(order.path("status").asText())
          && (NO_ACTIVE_APPROVAL.contains(status) || (initiator && ("PENDING".equals(status) || recoverable(record)))));
      result.put("canDelete", writer && stoppable && Set.of("销售订单", "海外提货单").contains(order.path("type").asText())
          && Set.of("草稿", "审批中", CANCELED_ORDER).contains(order.path("status").asText())
          && (Set.of("REJECTED", "CANCELED", "DELETED").contains(status) || ("FAILED".equals(status) && !hasInstance(record)))
          && (!hasInstance(record) || CANCELED_ORDER.equals(order.path("status").asText())));
      if (!openId.isBlank() && openId.equals(record.path("openId").asText())
          && (recoverable(record) || (FeishuApprovalEvidence.retryable(record) && evidenceOrderMatches(record, order)))
          && record.path("form").isArray() && !record.path("uuid").asText().isBlank())
        result.put("canRetryOriginal", true).put("originalVersion", record.path("uuid").asText());
      return result;
    }).toList();
  }

  /** The order snapshot and durable queue entry commit together, before any external request. */
  public ObjectNode createAndSubmit(String orderId, JsonNode input, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    var existing = load(orderId, false);
    var current = db.state(false);
    requireVisibleApproval(findOrder(current, orderId), existing, actor);
    if (BusinessService.isTaxDeclaration(findOrder(input.path("data"), orderId)))
      TaxOrderAccess.requireDeclaration(actor);
    String openId = submissionOpenId(actor);
    if (reuseSubmission(existing, false)) {
      requireReusableTransferredApproval(orderId, existing, approvalOrder(current, orderId));
      requireSameCreation(current, existing, input, openId, orderId);
      return result(current, existing);
    }
    requireNotTransferred(orderId);
    requireSubmissionVersion(existing, input.path("approval"), false);
    var requestedOrder = approvalOrder(input.path("data"), orderId);
    if (actor.shopRestricted()) TaxOrderAccess.requireVisible(requestedOrder, actor);
    var requestId = requestedOrder.path("approvalRequestId");
    require(requestId.isTextual() && !requestId.asText().isBlank() && requestId.asText().length() <= 128,
        "审批提交请求编号缺失，请刷新订单后重新提交");
    String orderType = requestedOrder.path("type").asText();
    var warehouse = resolveShipping(requestedOrder, input.path("approval"), actor);
    ObjectNode submissionInput = input.deepCopy();
    OrderWarehouse.apply(approvalOrder(submissionInput.path("data"), orderId), warehouse);
    submissionInput.set("approval", OrderWarehouse.approval(input.path("approval"), warehouse));
    String approvalCode = configuredCode(orderType);
    JsonNode definition = client.definition(approvalCode);
    var result = tx.execute(transaction -> {
      var priorState = db.state(true);
      var previous = load(orderId, true);
      var prior = findOrder(priorState, orderId);
      requireVisibleApproval(prior, previous, actor);
      if (reuseSubmission(previous, false)) {
        requireSameCreation(priorState, previous, input, openId, orderId);
        return result(priorState, previous);
      }
      requireSubmissionVersion(previous, input.path("approval"), false);
      if (prior != null)
        require(APPROVAL_TYPES.contains(prior.path("type").asText()) && SUBMITTABLE.contains(prior.path("status").asText()),
            "仅草稿或待审批的订单可提交飞书审批");
      JsonNode state = business.saveForFeishuApproval(submissionInput, actor, orderId);
      var order = approvalOrder(state, orderId);
      require(orderType.equals(order.path("type").asText()), "订单类型已更新，请刷新后重新发起审批");
      require("审批中".equals(order.path("status").asText()), "订单须提交后才能自动发起飞书审批");
      var record = newSubmission(openId, approvalCode, definition, order, state, submissionInput.path("approval"), actor)
          .put("status", "QUEUED").put("automatic", true);
      preserveHistory(previous, record);
      store(record);
      return result(state, record);
    });
    dispatchQueued(orderId);
    return result;
  }

  void dispatchQueued(String orderId) {
    try {
      executor.execute(() -> {
        try { dispatchAutomatic(orderId); }
        catch (RuntimeException failure) {
          LOG.warn("Unable to send queued Feishu approval for order {}: {}", orderId, failure.getClass().getSimpleName());
        }
      });
    } catch (TaskRejectedException failure) {
      LOG.warn("Queued Feishu approval for order {} will be sent by the scheduler", orderId);
    }
  }

  record EditorPreparation(String openId, String approvalCode, JsonNode definition, OrderWarehouse.Selection warehouse) {}

  private OrderWarehouse.Selection resolveShipping(JsonNode order, JsonNode input, Actor actor) {
    if (actor.scope().enabled() && JushuitanCreditPushPolicy.optedIn(order) && !LegacyHistoryPolicy.imported(order)) {
      String shopId = JushuitanCreditPushPolicy.identifier(order.at("/approvalDraft/shopId"));
      require(!shopId.isEmpty(), "请选择可推送的聚水潭店铺，或先保存草稿");
      actor.scope().requireShop(shopId);
      if (warehouseDirectory != null && !jstReadOnly) warehouseDirectory.checkPlannedUploadShop(shopId);
    }
    return OrderWarehouse.resolve(order, input, warehouseDirectory);
  }

  EditorPreparation prepareEditor(JsonNode order, JsonNode input, Actor actor) {
    String openId = submissionOpenId(actor);
    var previous = load(order.path("id").asText(), false);
    requireVisibleApproval(order, previous, actor);
    requireNotTransferred(order.path("id").asText());
    requireSubmissionVersion(previous, input, false);
    var warehouse = resolveShipping(order, input, actor);
    String code = configuredCode(order.path("type").asText());
    return new EditorPreparation(openId, code, client.definition(code), warehouse);
  }

  boolean reusableEditor(JsonNode state, String orderId, JsonNode incoming, JsonNode approvalInput, String requestId, Actor actor) {
    var record = load(orderId, false);
    if (!reuseSubmission(record, false)) return false;
    var order = approvalOrder(state, orderId);
    requireVisibleApproval(order, record, actor);
    String openId = submissionOpenId(actor);
    requireReusableTransferredApproval(orderId, record, order);
    var submitted = incoming.deepCopy(); ((ObjectNode) submitted).put("approvalRequestId", requestId);
    var input = db.object(); input.putObject("data").putArray("orders").add(submitted);
    requireSameCreation(state, record, input, openId, orderId);
    // Legacy requests predate the durable command ledger. Bind their editable content to the frozen approval.
    for (String field : List.of("type", "owner", "customerId", "items", "total", "note", "attachments", "approvalDraft", "paymentDetails", "method", "taxDeclaration"))
      if (incoming.has(field) && !LegacyHistoryPolicy.same(incoming.path(field), record.path("orderSnapshot").path(field)))
        throw new ApiException(409, "本次请求编号的原审批内容不同，请核对原请求");
    if (approvalInput.isObject()) for (var field : approvalInput.properties()) {
      JsonNode expected;
      if (Set.of("retryVersion", "originalVersion").contains(field.getKey())) expected = record.path("uuid");
      else if ("retryOriginal".equals(field.getKey())) expected = com.fasterxml.jackson.databind.node.BooleanNode.TRUE;
      else if ("paymentDetails".equals(field.getKey())) expected = record.path("orderSnapshot").path("paymentDetails");
      else expected = record.path("orderSnapshot").path("approvalDraft").path(field.getKey());
      if (expected.isMissingNode() || !LegacyHistoryPolicy.same(expected, field.getValue()))
        throw new ApiException(409, "无法确认本次审批信息与原请求一致，请核对原审批");
    }
    return true;
  }

  /** No dispatch here: the editor also has a durable request result to commit. */
  ObjectNode queueEditorLocked(JsonNode priorState, JsonNode state, String orderId, JsonNode input,
      Actor actor, EditorPreparation prepared) {
    var previous = load(orderId, true);
    var prior = findOrder(priorState, orderId);
    requireVisibleApproval(prior, previous, actor);
    requireNotTransferred(orderId);
    requireSubmissionVersion(previous, input, false);
    if (prior != null) require(APPROVAL_TYPES.contains(prior.path("type").asText())
        && SUBMITTABLE.contains(prior.path("status").asText()), "仅草稿或待审批的订单可提交飞书审批");
    var order = approvalOrder(state, orderId);
    require("审批中".equals(order.path("status").asText()), "订单须提交后才能自动发起飞书审批");
    var record = newSubmission(prepared.openId(), prepared.approvalCode(), prepared.definition(), order, state,
        OrderWarehouse.approval(input, prepared.warehouse()), actor).put("status", "QUEUED").put("automatic", true);
    preserveHistory(previous, record);
    store(record);
    return publicRecord(record);
  }

  ObjectNode editorRecord(JsonNode record, JsonNode order, Actor actor) {
    if (record == null || record.isNull()) return null;
    if (!TaxOrderAccess.visible(record.path("orderSnapshot"), actor)
        || (order != null && !TaxOrderAccess.visible(order, actor))) return null;
    var result = publicRecord(record);
    String openId = actor.permissions().contains("business.write") && client.identityReady() ? openId(actor) : "";
    boolean writer = actor.permissions().contains("business.write");
    boolean stoppable = order != null && !order.hasNonNull("deletedAt") && !JushuitanDocumentService.isSettlement(order)
        && APPROVAL_TYPES.contains(order.path("type").asText()) && BusinessService.canStopFinancially(db, order);
    String status = record.path("status").asText();
    boolean initiator = !openId.isBlank() && openId.equals(record.path("openId").asText());
    result.put("canCancel", writer && stoppable && SUBMITTABLE.contains(order.path("status").asText())
        && (NO_ACTIVE_APPROVAL.contains(status) || (initiator && ("PENDING".equals(status) || recoverable(record)))));
    result.put("canDelete", writer && stoppable && Set.of("销售订单", "海外提货单").contains(order.path("type").asText())
        && Set.of("草稿", "审批中", CANCELED_ORDER).contains(order.path("status").asText())
        && (Set.of("REJECTED", "CANCELED", "DELETED").contains(status) || ("FAILED".equals(status) && !hasInstance(record)))
        && (!hasInstance(record) || CANCELED_ORDER.equals(order.path("status").asText())));
    if (initiator && (recoverable(record) || (FeishuApprovalEvidence.retryable(record) && evidenceOrderMatches(record, order)))
        && record.path("form").isArray() && !record.path("uuid").asText().isBlank())
      result.put("canRetryOriginal", true).put("originalVersion", record.path("uuid").asText());
    return result;
  }

  record SettlementPreparation(String openId, String approvalCode, JsonNode definition) {}

  SettlementPreparation prepareSettlement(Actor actor) {
    String openId = submissionOpenId(actor);
    String code = configuredCode("销售订单");
    return new SettlementPreparation(openId, code, client.definition(code));
  }

  ObjectNode existingSettlement(String orderId, String requestId, Actor actor) {
    var state = db.state(false);
    var order = findOrder(state, orderId);
    if (order != null) TaxOrderAccess.requireVisible(order, actor);
    return existingSettlement(state, orderId, requestId, submissionOpenId(actor));
  }

  ObjectNode existingSettlement(JsonNode state, String orderId, String requestId, String openId) {
    for (var order : state.path("orders")) {
      if (!orderId.equals(order.path("id").asText())) continue;
      var record = load(orderId, false);
      require(JushuitanDocumentService.isSettlement(order) && requestId.equals(order.path("approvalRequestId").asText())
          && record != null && openId.equals(record.path("openId").asText()),
          "结算补录提交编号已被使用，请刷新后重新提交");
      return result(state, record);
    }
    return null;
  }

  /** The settlement creator owns the transaction containing the order, ERP links and approval queue. */
  ObjectNode queueSettlement(JsonNode state, JsonNode order, JsonNode input, Actor actor, SettlementPreparation prepared) {
    var record = newSubmission(prepared.openId(), prepared.approvalCode(), prepared.definition(), order,
        state, input, actor).put("status", "QUEUED").put("automatic", true);
    store(record);
    return result(state, record);
  }

  private void requireSameCreation(JsonNode state, JsonNode approval, JsonNode input, String openId, String orderId) {
    var requested = findOrder(input.path("data"), orderId);
    String requestedId = requested == null ? "" : requested.path("approvalRequestId").asText(), persistedId = "";
    for (var order : state.path("orders"))
      if (orderId.equals(order.path("id").asText())) persistedId = order.path("approvalRequestId").asText();
    if (requestedId.isBlank() || !requestedId.equals(persistedId) || !openId.equals(approval.path("openId").asText()))
      throw new ApiException(409, "订单编号已被另一笔提交使用，请刷新订单后重新提交");
    if (!JushuitanCreditPushPolicy.sameFreight(requested, approval.path("orderSnapshot"))
        || !FreightMode.same(requested, approval.path("orderSnapshot")))
      throw new ApiException(409, "运费与原审批请求不一致，请核对原订单");
  }

  private ObjectNode result(JsonNode state, JsonNode approval) {
    var result = db.object();
    result.set("state", state);
    result.set("approval", publicRecord(approval));
    return result;
  }

  private String submissionOpenId(Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    require(client.identityReady(), "尚未配置飞书审批应用");
    String openId = openId(actor);
    require(!openId.isEmpty(), "请用已绑定的飞书账号发起审批");
    return openId;
  }

  private String configuredCode(String orderType) {
    require(client.ready(orderType), orderType + "飞书审批尚未配置完成");
    return client.approvalCode(orderType);
  }

  public ObjectNode submit(String orderId, JsonNode input, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    boolean retryOriginal = input.path("retryOriginal").booleanValue();
    var existing = load(orderId, false);
    var requestedOrder = approvalOrder(db.state(false), orderId);
    requireVisibleApproval(requestedOrder, existing, actor);
    String openId = submissionOpenId(actor);
    if (reuseSubmission(existing, retryOriginal)) requireReusableTransferredApproval(orderId, existing, requestedOrder);
    else requireNotTransferred(orderId);
    String orderType = requestedOrder.path("type").asText();
    String approvalCode = null;
    JsonNode definition;
    OrderWarehouse.Selection warehouse = null;
    if (reuseSubmission(existing, retryOriginal)) {
      definition = null;
    } else {
      requireSubmissionVersion(existing, input, retryOriginal);
      if (!retryOriginal) warehouse = resolveShipping(requestedOrder, input, actor);
      approvalCode = retryOriginal ? null : configuredCode(orderType);
      definition = retryOriginal ? null : client.definition(approvalCode);
    }
    final String selectedCode = approvalCode;
    final OrderWarehouse.Selection selectedWarehouse = warehouse;
    var claim = tx.execute(transaction -> {
      var state = db.state(true);
      var order = approvalOrder(state, orderId);
      var record = load(orderId, true);
      requireVisibleApproval(order, record, actor);
      if (reuseSubmission(record, retryOriginal)) return new Submission(record, "", false);
      requireSubmissionVersion(record, input, retryOriginal);
      require(SUBMITTABLE.contains(order.path("status").asText()), "仅草稿或待审批的订单可发起飞书审批");

      if (retryOriginal) {
        require(record.path("openId").asText().equals(openId), "请由原发起人重试这笔飞书审批");
        require(!record.path("approvalCode").asText().isBlank(), "原审批模板信息缺失，请先核对飞书审批状态");
        require(record.path("form").isArray(), "原审批提交信息缺失，请先核对飞书审批状态");
        require(!FeishuApprovalEvidence.retryable(record) || evidenceOrderMatches(record, order),
            "预收款内容或凭证已修改，请按新内容重新提交审批，不能继续旧申请");
        return claim(record, !FeishuApprovalEvidence.retryable(record));
      }
      if (definition == null) throw new ApiException(409, SUBMISSION_CHANGED);
      require(orderType.equals(order.path("type").asText()), "订单类型已更新，请刷新后重新发起审批");
      require(!input.has("orderUpdated") || (input.path("orderUpdated").isTextual()
          && input.path("orderUpdated").asText().equals(order.path("updated").asText())),
          "订单内容已更新，请刷新后重新填写审批信息");
      // A legacy tax draft may still have an old warehouse. Check the original choice before applying the fixed route.
      require(selectedWarehouse != null && BusinessService.isTaxDeclaration(order) == BusinessService.isTaxDeclaration(requestedOrder)
          && OrderWarehouse.planned(order).id().equals(OrderWarehouse.planned(requestedOrder).id()),
          "订单中的计划发货仓库已变化，请刷新后重新提交");
      require(order.at("/approvalDraft/shopId").equals(requestedOrder.at("/approvalDraft/shopId"))
          && JushuitanCreditPushPolicy.optedIn(order) == JushuitanCreditPushPolicy.optedIn(requestedOrder),
          "订单中的推送店铺或推送方式已变化，请刷新后重新提交");
      if (selectedWarehouse.selected() && !OrderWarehouse.planned(order).equals(selectedWarehouse)) {
        OrderWarehouse.apply(order, selectedWarehouse);
        order.put("updated", LocalDateTime.now(SHANGHAI).format(ORDER_TIME));
        ((ObjectNode) state).put("revision", state.path("revision").asLong() + 1);
        db.state(state);
      }
      if ("草稿".equals(order.path("status").asText())) updateOrderStatus(state, order, "审批中");
      var next = newSubmission(openId, selectedCode, definition, order, state,
          OrderWarehouse.approval(input, selectedWarehouse), actor);
      preserveHistory(record, next);
      return claim(next, false);
    });
    if (claim.attempt().isEmpty()) return publicRecord(claim.record());
    return dispatch(claim);
  }

  private ObjectNode newSubmission(String openId, String approvalCode, JsonNode definition, JsonNode order, JsonNode state,
      JsonNode input, Actor actor) {
    LegacyHistoryPolicy.requireApprovalReady(db, order);
    requireNotTransferred(order.path("id").asText());
    JsonNode products = state.path("products");
    FreightMode.validate(order, products);
    if (FreightMode.needsProduct(order)) FreightMode.product(products, jstEnvironment);
    String orderId = order.path("id").asText();
    JsonNode approval = input;
    if ("预收款订单".equals(order.path("type").asText())) {
      approval = PrepaymentPaymentDetails.approval(order, input);
      if (PrepaymentPaymentDetails.hasDetails(order)) {
        for (var line : order.path("paymentDetails")) business.requireEnabledPaymentMethod(line.path("method"));
      } else business.requireEnabledPaymentMethod(order.path("method"));
    }
    if ("预收款订单".equals(order.path("type").asText()) && order.hasNonNull("attachments")) {
      ObjectNode snapshot = order.deepCopy();
      snapshot.set("attachments", business.receiptEvidence(order.path("attachments")));
      order = snapshot;
    }
    if (JushuitanDocumentService.isSettlement(order)) {
      ObjectNode snapshot = order.deepCopy();
      var sales = snapshot.withObject("settlement").putArray("sales");
      for (var row : db.rows("SELECT shop_id,o_id,so_id,sale_metadata FROM jst_document_sales WHERE environment=? AND order_id=? ORDER BY shop_id,o_id", jstEnvironment, orderId)) {
        Object raw = row.get("sale_metadata");
        ObjectNode sale = raw == null ? db.object() : (ObjectNode) db.parse(raw.toString()).deepCopy();
        sale.put("id", row.get("o_id").toString()).put("shopId", row.get("shop_id").toString())
            .put("soId", row.get("so_id").toString());
        sales.add(sale);
      }
      order = snapshot;
    }
    String ownerOpenId = FeishuSalesApprovalForm.requiresOwnerIdentity(mapper, definition) ? ownerOpenId(order) : "";
    var form = FeishuSalesApprovalForm.build(mapper, definition, order, products, approval, ownerOpenId);
    if (BusinessService.isTaxDeclaration(order)) {
      retainTaxApprovalDetails((ObjectNode) order, approval);
      Objects.requireNonNull(taxTransfers, "Tax transfer service").validateSubmission(state, order, actor.name());
      db.state(state);
    }
    var record = db.object().put("orderId", orderId).put("orderType", order.path("type").asText()).put("approvalCode", approvalCode)
        .put("uuid", UUID.randomUUID().toString()).put("openId", openId).put("createdAt", CrmRepository.now());
    if (LegacyHistoryPolicy.imported(order)) {
      var policy = LegacyHistoryPolicy.policy(db, orderId);
      record.put("historicalOwner", order.path("owner").asText());
      if (policy != null) {
        record.put("continuationOwnerAccount", policy.path("ownerAccount").asText());
        record.put("continuationOwnerDisplayName", policy.path("continuationOwnerDisplayName").asText());
      }
    }
    if (BusinessService.isTaxDeclaration(order)) record.put("submittedBy", actor.name());
    // New multi-row proposals send the durable JSON number representation on their first call as well.
    record.set("form", PrepaymentPaymentDetails.hasDetails(order) ? db.parse(db.encode(form)) : form);
    record.set("orderSnapshot", order.deepCopy());
    if ("预收款订单".equals(order.path("type").asText())) {
      var evidence = FeishuApprovalEvidence.plan(mapper, definition, order.path("attachments"));
      if (evidence != null) record.set(FeishuApprovalEvidence.FIELD, evidence);
    }
    if (!BusinessService.isTaxDeclaration(order)) {
      JushuitanCreditPushPolicy.markSubmission(record, order, products, jstEnvironment);
      JushuitanCreditPushService.registerSubmission(db, record, order, products, jstEnvironment, preapproval);
    }
    db.audit(actor.name(), "发起飞书" + order.path("type").asText() + "审批：" + OrderNumbers.display(order));
    return record;
  }

  /** Keep the approved recipient and discounts in the source snapshot used by the overseas draft. */
  private void retainTaxApprovalDetails(ObjectNode order, JsonNode input) {
    for (String key : List.of("recipientName", "recipientPhone", "recipientAddress")) {
      if (!input.has(key)) continue;
      String value = input.path(key).asText().strip();
      int max = switch (key) { case "recipientName" -> 100; case "recipientPhone" -> 50; default -> 500; };
      require(value.length() <= max, "收货信息过长，请重新填写");
      order.withObject("approvalDraft").put(key, value);
    }
    if (!input.has("discounts")) return;
    var discounts = input.path("discounts");
    var items = order.path("items");
    require(discounts.isArray() && discounts.size() == items.size(), "请逐项填写商品折扣");
    var saved = mapper.createArrayNode();
    for (int i = 0; i < discounts.size(); i++) {
      var value = discounts.get(i);
      require((value.isNumber() || value.isTextual()) && value.asText().length() <= 64, "请填写有效的折扣");
      BigDecimal discount;
      try { discount = new BigDecimal(value.asText()).stripTrailingZeros(); }
      catch (NumberFormatException invalid) { throw new ApiException("请填写有效的折扣"); }
      require(discount.signum() >= 0 && discount.scale() <= 6
          && discount.compareTo(new BigDecimal("999999999999.99")) <= 0, "请填写有效的折扣");
      if (discount.scale() < 0) discount = discount.setScale(0);
      saved.add(discount);
      ((ObjectNode) items.get(i)).put("approvalDiscount", discount);
    }
    order.withObject("approvalDraft").set("discounts", saved);
  }

  private void requireNotTransferred(String orderId) {
    require(db.rows("SELECT order_id FROM overseas_tax_transfers WHERE order_id=?", orderId).isEmpty(),
        "订单已转交海外处理，不能重新发起国内审批");
  }

  private void requireReusableTransferredApproval(String orderId, JsonNode approval, JsonNode order) {
    if (db.rows("SELECT order_id FROM overseas_tax_transfers WHERE order_id=?", orderId).isEmpty()) return;
    require(approval != null && "APPROVED".equals(approval.path("status").asText())
        && !approval.path("instanceCode").asText().isBlank() && !approval.path("uuid").asText().isBlank()
        && BusinessService.isTaxDeclaration(approval.path("orderSnapshot"))
        && BusinessService.isTaxDeclaration(order) && "已批准".equals(order.path("status").asText()),
        "订单已转交海外处理，不能重新发起国内审批");
  }

  private String ownerOpenId(JsonNode order) {
    if (LegacyHistoryPolicy.imported(order)) {
      var policy = LegacyHistoryPolicy.policy(db, order.path("id").asText());
      String account = policy == null ? "" : policy.path("ownerAccount").asText();
      require(!account.isBlank(), "请先在历史订单核对中明确选择本次新审批的续办负责人");
      var bound = db.rows("""
          SELECT DISTINCT i.open_id FROM feishu_identities i
          JOIN user_profiles p ON p.name=i.user_name
          WHERE i.app_id=? AND i.user_name=? AND p.status='启用'
          """, client.appId(), account);
      require(bound.size() == 1 && bound.getFirst().get("open_id") instanceof String
          && !bound.getFirst().get("open_id").toString().isBlank(), "续办负责人尚未绑定当前应用的启用飞书账号");
      return bound.getFirst().get("open_id").toString();
    }
    String owner = order.path("owner").asText().strip();
    var identities = db.rows("""
        SELECT DISTINCT i.open_id FROM feishu_identities i
        JOIN user_profiles p ON p.name=i.user_name
        WHERE i.app_id=? AND p.status='启用' AND (i.user_name=? OR p.display_name=?)
        """, client.appId(), owner, owner);
    if (identities.size() != 1 || !(identities.getFirst().get("open_id") instanceof String openId) || openId.isBlank())
      throw new ApiException(422, "签单人需唯一绑定启用的飞书账号，请核对用户资料后重试");
    return openId;
  }

  private Submission claim(ObjectNode record, boolean retry) {
    String attempt = UUID.randomUUID().toString();
    record.put("status", "SUBMITTING").put("attempt", attempt)
        .put("leaseUntil", System.currentTimeMillis() + SUBMISSION_LEASE_MS);
    record.remove("message");
    store(record);
    return new Submission(record, attempt, retry);
  }

  private void dispatchAutomatic(String orderId) {
    var claim = tx.execute(transaction -> {
      var record = load(orderId, true);
      if (record == null || !record.path("automatic").asBoolean()) return null;
      boolean retry = expired(record);
      if (!retry && !queued(record)) return null;
      return claim(record, retry);
    });
    if (claim != null) dispatch(claim);
  }

  private ObjectNode dispatch(Submission claim) {
    String instanceCode;
    try {
      FeishuApprovalEvidence.prepare(claim.record(), new AssetService(db), client, value -> evidenceCheckpoint(claim, value));
      FeishuApprovalEvidence.beforeCreate(claim.record(), value -> evidenceCheckpoint(claim, value));
    } catch (ApiException failure) {
      if (!FeishuApprovalEvidence.attempted(claim.record())) {
        return evidenceFailure(claim);
      }
      return finishSubmission(claim, "", "UNKNOWN", "原审批凭证尚待核对，请同步原审批；不会重新上传或更换凭证");
    }
    try {
      instanceCode = client.create(claim.record().path("approvalCode").asText(), claim.record().path("openId").asText(), claim.record().path("uuid").asText(),
          (ArrayNode) claim.record().path("form"));
    } catch (FeishuApprovalClient.Rejected failure) {
      return finishSubmission(claim, "", claim.retry() ? "UNKNOWN" : "FAILED", failure.getMessage());
    } catch (FeishuApprovalClient.Uncertain failure) {
      return finishSubmission(claim, "", "UNKNOWN", failure.getMessage());
    } catch (ApiException failure) {
      return finishSubmission(claim, "", claim.retry() ? "UNKNOWN" : "FAILED", failure.getMessage());
    }
    return finishSubmission(claim, instanceCode, "PENDING", "");
  }

  private void evidenceCheckpoint(Submission claim, ObjectNode prepared) {
    tx.executeWithoutResult(transaction -> {
      db.state(true);
      var current = load(claim.record().path("orderId").asText(), true);
      require(current != null && claim.attempt().equals(current.path("attempt").asText())
          && "SUBMITTING".equals(current.path("status").asText()), "凭证上传申请已变化，请刷新核对原申请");
      if (FeishuApprovalEvidence.attempted(current)) {
        require(current.path("form").equals(prepared.path("form")), "原审批表单已冻结，不能在重试时更换凭证或金额");
      } else {
        prepared.set("form", db.parse(db.encode(prepared.path("form"))));
      }
      current.set(FeishuApprovalEvidence.FIELD, prepared.path(FeishuApprovalEvidence.FIELD).deepCopy());
      current.set("form", prepared.path("form").deepCopy());
      current.put("leaseUntil", System.currentTimeMillis() + SUBMISSION_LEASE_MS);
      store(current);
    });
  }

  private ObjectNode evidenceFailure(Submission claim) {
    return tx.execute(transaction -> {
      db.state(true);
      var current = load(claim.record().path("orderId").asText(), true);
      require(current != null, "未找到飞书审批记录");
      if (!claim.attempt().equals(current.path("attempt").asText())) return publicRecord(current);
      require(!FeishuApprovalEvidence.attempted(current), "原审批已提交，请同步核对");
      ((ObjectNode)current.path(FeishuApprovalEvidence.FIELD)).put("preparationFailed", true);
      store(current);
      return finishSubmission(claim, "", "FAILED", "凭证尚未上传至飞书，审批未发起；图片已保存在CRM，可重试原审批");
    });
  }

  private ObjectNode finishSubmission(Submission claim, String instanceCode, String status, String message) {
    return tx.execute(transaction -> {
      String orderId = claim.record().path("orderId").asText();
      var state = db.state(true);
      var current = load(orderId, true);
      require(current != null, "未找到飞书审批记录");
      if (!claim.attempt().equals(current.path("attempt").asText())) return publicRecord(current);
      current.put("status", status);
      current.remove(List.of("attempt", "leaseUntil"));
      if (!message.isBlank()) current.put("message", message);
      if (!instanceCode.isBlank()) {
        current.put("instanceCode", instanceCode);
        var order = approvalOrder(state, orderId);
        if (order.path("status").asText().equals("草稿")) updateOrderStatus(state, order, "审批中");
      }
      if (status.equals("FAILED")) {
        var order = approvalOrder(state, orderId);
        if (!order.path("status").asText().equals("草稿")) updateOrderStatus(state, order, "草稿");
      }
      if (!status.equals("UNKNOWN") && !status.equals("FAILED")) current.remove("form");
      store(current);
      return publicRecord(current);
    });
  }

  public ObjectNode sync(String orderId, Actor actor) {
    actor.require("business.read");
    var record = load(orderId, false);
    var order = approvalOrder(db.state(false), orderId);
    requireVisibleApproval(order, record, actor);
    require(record != null, "该订单尚未发起飞书审批");
    if (canCheckModification(record) && JushuitanCreditPushPolicy.optedIn(order)
        && "已批准".equals(order.path("status").asText()))
      return publicRecord(syncModification(record, actor.permissions().containsAll(Set.of("business.write", "order.approve"))));
    return publicRecord(recoverable(record) ? recover(record) : refresh(record));
  }

  private boolean canCheckModification(JsonNode record) {
    return warehouseDirectory != null && "APPROVED".equals(record.path("status").asText())
        && hasInstance(record) && JushuitanCreditPushPolicy.optedIn(record.path("orderSnapshot"))
        && record.path("orderId").equals(record.at("/orderSnapshot/id"))
        && !record.path("openId").asText().isBlank() && !record.path("approvalCode").asText().isBlank();
  }

  // Production needs an explicit activation time. A deployment must never rewrite old orders en masse.
  private boolean autoSyncEnabled(Instant approvedAt) {
    if (jstReadOnly) return false;
    if (nativeSyncSince.isBlank()) return "sandbox".equals(jstEnvironment);
    try { return !approvedAt.isBefore(Instant.parse(nativeSyncSince)); }
    catch (java.time.format.DateTimeParseException invalid) { return false; }
  }

  private record Observation(JsonNode shipment, boolean changesEnabled, String problem) {
    boolean matches(ObjectNode current) {
      return current != null && shipment != null && shipment.path("updatedAt").equals(current.path("updatedAt"))
          && shipment.path("editVersion").equals(current.path("editVersion"))
          && sameModification(shipment.path("lastExternalObservation"), current.path("lastExternalObservation"));
    }
  }
  private record SyncResult(ObjectNode approval, String dispatchId) {}

  private static boolean sameModification(JsonNode left, JsonNode right) {
    // JSON persistence can turn an exact decimal into another numeric node type.
    return left.equals((a, b) -> a.isNumber() && b.isNumber()
        ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b) ? 0 : 1, right);
  }

  private ObjectNode syncModification(ObjectNode record, boolean authorized) {
    var edit = FeishuNativeModification.verify(client, mapper, record, matchingInstance(record));
    if (edit == null) return record;
    String orderId = record.path("orderId").asText();
    boolean automatic = "APPROVED".equals(edit.summary().path("status").asText())
        && authorized && autoSyncEnabled(Instant.parse(edit.summary().path("approvedAt").asText()));
    var observed = automatic ? observeNativeEdit(orderId, edit, true) : null;
    var result = recordModification(record, edit, observed);
    if (result.dispatchId() == null) return result.approval();

    // The mutation ID and target are committed before the only network write. A timeout is
    // resolved by observation on this or a later pass, never by another submission.
    warehouseDirectory.dispatchNativeChange(orderId, result.dispatchId());
    return recordModification(result.approval(), edit, observeNativeEdit(orderId, edit, false)).approval();
  }

  private Observation observeNativeEdit(String orderId, FeishuNativeModification.Verified edit, boolean mayWrite) {
    var shipment = warehouseDirectory.externalApprovalRecord(orderId, false);
    if (shipment == null || NativeModificationSync.closed(shipment) || shipment.hasNonNull("executionApproval")
        || !edit.summary().path("total").isNumber() || edit.summary().path("subtotalMismatch").asBoolean()
        || !jstEnvironment.equals(shipment.path("environment").asText()) || !shipment.path("creditFulfillment").asBoolean())
      return null;
    try {
      var refreshed = warehouseDirectory.syncNativeModification(orderId);
      boolean writable = mayWrite && !refreshed.hasNonNull("externalDifference")
          && !refreshed.hasNonNull("syncError") && warehouseDirectory.nativeChangesEnabled();
      return new Observation(refreshed, writable, "");
    } catch (ApiException blocked) {
      return new Observation(null, false, blocked.getMessage());
    }
  }

  private SyncResult recordModification(ObjectNode record, FeishuNativeModification.Verified edit, Observation observed) {
    String orderId = record.path("orderId").asText();
    var summary = edit.summary().deepCopy();
    return tx.execute(transaction -> {
      var state = (ObjectNode) db.state(true);
      var order = approvalOrder(state, orderId);
      var current = load(orderId, true);
      require(current != null && canCheckModification(current) && JushuitanCreditPushPolicy.optedIn(order)
          && "已批准".equals(order.path("status").asText())
          && current.path("uuid").equals(record.path("uuid"))
          && current.path("instanceCode").equals(record.path("instanceCode"))
          && current.path("approvalCode").equals(record.path("approvalCode"))
          && current.path("orderSnapshot").equals(record.path("orderSnapshot"))
          && current.path("openId").equals(record.path("openId")), SUBMISSION_CHANGED);
      var previous = current.path("nativeModification");
      var pending = current.path("nativeModificationPending");
      if (!sameModification(previous, record.path("nativeModification"))
          || !sameModification(pending, record.path("nativeModificationPending"))) return new SyncResult(current, null);
      // Leave the original approval and any earlier edit's execution/review status untouched.
      String status = summary.path("status").asText();
      if (!"APPROVED".equals(status)) {
        if ("PENDING".equals(status)) {
          if (sameModification(summary, pending)) return new SyncResult(current, null);
          current.set("nativeModificationPending", summary);
        } else {
          require(Set.of("REJECTED", "CANCELED", "DELETED").contains(status), "飞书修改审批状态尚未核实");
          if (!summary.path("instanceCode").equals(pending.path("instanceCode"))) return new SyncResult(current, null);
          current.remove("nativeModificationPending");
        }
        storeModification(current, order, summary);
        return new SyncResult(current, null);
      }
      if (pending.isObject()) {
        require(summary.path("instanceCode").equals(pending.path("instanceCode")), SUBMISSION_CHANGED);
        current.remove("nativeModificationPending");
      }
      var shipment = warehouseDirectory.externalApprovalRecord(orderId, true);
      require(shipment == null || jstEnvironment.equals(shipment.path("environment").asText()),
          "聚水潭记录与当前环境不一致，请核对");
      FeishuNativeModification.reconcile(summary, shipment, order);
      String dispatchId = null;
      if (observed != null && "REVIEW".equals(summary.path("applicationStatus").asText())) {
        NativeModificationSync.Decision decision = null;
        try {
          require(observed.problem().isBlank(), observed.problem());
          require(observed.matches(shipment),
              "核对期间订单状态有更新，请稍后同步");
          warehouseDirectory.requireNoPendingReceipt(orderId);
          var plan = NativeModificationSync.evaluate(mapper, jstEnvironment, state, order, current, shipment, edit);
          require(plan.mutation() == null || observed.changesEnabled(), "聚水潭变更接口未启用，请核对收件信息或发货备注");
          decision = plan;
        } catch (ApiException blocked) {
          summary.put("message", "飞书修改已通过，应收暂未变更。" + blocked.getMessage());
          if (shipment != null && !NativeModificationSync.closed(shipment)
              && summary.path("instanceCode").equals(shipment.at("/change/nativeInstanceCode"))
              && Set.of("UNKNOWN","PENDING").contains(shipment.at("/change/status").asText())
              && System.currentTimeMillis() - shipment.path("startedAt").asLong() < SUBMISSION_LEASE_MS)
            summary.put("applicationStatus", "SYNCING").put("message", "已发起聚水潭变更，正在核对实际结果，不会重复发送。");
        }
        // Persistence errors must roll back the entire transaction, never become a review message.
        if (decision != null && decision.mutation() != null) {
          var change = decision.mutation();
          shipment.put("busy", true).put("startedAt", System.currentTimeMillis()).set("change", change);
          warehouseDirectory.storeExternalApproval(shipment);
          dispatchId = change.path("id").asText();
          summary.put("applicationStatus", "SYNCING").put("message", "飞书修改已通过，正在同步并核对聚水潭。");
        } else if (decision != null) {
          warehouseDirectory.commitCreditExecution(state, shipment, order, decision.effective(), decision.marker(),
              "飞书审批自动同步", "飞书已批准修改 " + summary.path("serialNumber").asText());
          FeishuNativeModification.reconcile(summary, shipment, order);
          require("APPLIED".equals(summary.path("applicationStatus").asText()), "飞书修改执行核验失败");
        }
      } else if (!pending.isObject() && observed == null && shipment != null && !NativeModificationSync.closed(shipment)
          && !shipment.hasNonNull("executionApproval") && summary.path("instanceCode").equals(previous.path("instanceCode"))
          && Set.of("SYNCING", "REVIEW").contains(previous.path("applicationStatus").asText())
          && !"MATCHED".equals(summary.path("applicationStatus").asText()) && !summary.path("subtotalMismatch").asBoolean()) {
        return new SyncResult(current, null);
      }
      if (!pending.isObject() && sameModification(summary, previous)) return new SyncResult(current, dispatchId);
      current.set("nativeModification", summary);
      storeModification(current, order, summary);
      return new SyncResult(current, dispatchId);
    });
  }

  private void storeModification(ObjectNode current, JsonNode order, ObjectNode summary) {
    store(current);
    var detail = db.object().put("type", "FEISHU_NATIVE_MODIFICATION").put("orderId", order.path("id").asText())
        .put("originalInstanceCode", current.path("instanceCode").asText());
    detail.set("modification", summary);
    db.audit("飞书审批", "同步飞书销售订单修改审批：" + OrderNumbers.display(order), detail);
  }

  private String modificationCursor = "";
  private String discoveryCursor = "";

  /** Keep the existing discrepancy queue independent of discovery of Feishu-first edits. */
  @Scheduled(initialDelay = 90000, fixedDelay = 300000)
  void pollModifications() {
    if (warehouseDirectory == null || !client.identityReady()) return;
    var checked = new java.util.HashSet<String>();
    modificationCursor = scanModifications(modificationCursor, false, checked);
    if (autoSyncEnabled(Instant.now())) discoveryCursor = scanModifications(discoveryCursor, true, checked);
  }

  private String scanModifications(String cursor, boolean discover, Set<String> checked) {
    String filter = discover ? """
          AND JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.status')) IN ('ACCEPTED','EXCEPTION')
        """ : """
          AND (JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.externalDifference.kind'))='CONTENT'
            OR JSON_UNQUOTE(JSON_EXTRACT(a.payload,'$.nativeModificationPending.status'))='PENDING'
            OR JSON_UNQUOTE(JSON_EXTRACT(a.payload,'$.nativeModification.applicationStatus'))='SYNCING'
            OR (JSON_UNQUOTE(JSON_EXTRACT(a.payload,'$.nativeModification.applicationStatus'))='REVIEW'
              AND JSON_EXTRACT(s.payload,'$.executionApproval') IS NOT NULL))
        """;
    for (var row : db.rows("""
        SELECT a.payload FROM feishu_order_approvals a LEFT JOIN jst_shipments s ON s.order_id=a.order_id
        WHERE a.status='APPROVED' AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.environment')),
              JSON_UNQUOTE(JSON_EXTRACT(a.payload,'$.creditPushEnvironment')))=?
          AND (JSON_EXTRACT(s.payload,'$.creditFulfillment')=TRUE OR (s.order_id IS NULL
              AND JSON_UNQUOTE(JSON_EXTRACT(a.payload,'$.nativeModificationPending.status'))='PENDING'))
        """ + filter + " ORDER BY (a.order_id > ?) DESC, a.order_id LIMIT 3", jstEnvironment, cursor)) {
      var record = (ObjectNode) db.parse(row.get("payload").toString());
      cursor = record.path("orderId").asText();
      if (!checked.add(cursor) || !canCheckModification(record)) continue;
      try { syncModification(record, true); }
      catch (ApiException failure) {
        LOG.warn("Unable to reconcile Feishu modification for order {}: {}", cursor, failure.status());
      }
    }
    return cursor;
  }

  public ObjectNode flow(String orderId, Actor actor) {
    actor.require("business.read");
    var order = approvalOrder(db.state(false), orderId);
    if (order.hasNonNull("deletedAt")) throw new ApiException(404, "未找到该订单");
    var record = load(orderId, false);
    requireVisibleApproval(order, record, actor);
    if (!hasInstance(record)) {
      String status = record == null ? "NOT_SUBMITTED" : publicRecord(record).path("status").asText("UNKNOWN");
      var flow = FeishuSalesApprovalFlow.empty(mapper, status);
      if (record != null && record.path("message").isTextual()) flow.set("message", record.path("message"));
      return flow;
    }
    var instance = matchingInstance(record);
    Map<String, String> names = new HashMap<>();
    for (var row : db.rows("""
        SELECT i.open_id, p.display_name FROM feishu_identities i
        JOIN user_profiles p ON p.name=i.user_name WHERE i.app_id=?
        """, client.appId())) {
      if (row.get("open_id") instanceof String openId && row.get("display_name") instanceof String displayName)
        names.put(openId, displayName);
    }
    Set<String> participants = new java.util.HashSet<>();
    collectParticipants(instance, participants);
    try { names.putAll(client.userNames(participants)); } catch (ApiException ignored) { }
    String instanceCode = record.path("instanceCode").asText();
    return FeishuSalesApprovalFlow.build(mapper, instance, names, task -> {
      var preview = client.previewAfter(instanceCode, task.path("id").asText(), task.path("open_id").asText());
      if (preview == null || !preview.isArray()) return preview;
      Set<String> future = new java.util.HashSet<>();
      for (var node : preview) for (var id : node.path("user_id_list")) future.add(id.asText());
      try { names.putAll(client.userNames(future)); } catch (ApiException ignored) { }
      return preview;
    });
  }

  public ObjectNode cancel(String orderId, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    var existing = load(orderId, false);
    if (recoverable(existing)) {
      requireVisibleApproval(approvalOrder(db.state(false), orderId), existing, actor);
      cancellationOpenId(existing, actor);
      recover(existing);
    }
    var claim = tx.execute(transaction -> {
      var state = db.state(true);
      var order = approvalOrder(state, orderId);
      var record = load(orderId, true);
      requireVisibleApproval(order, record, actor);
      if (CANCELED_ORDER.equals(order.path("status").asText()))
        return new Cancellation(cancelResult(state, record), null, false);
      require(SUBMITTABLE.contains(order.path("status").asText()), "仅草稿或待审批的订单可取消");
      require(unpaid(order), "已有收款的订单不能取消");
      require(BusinessService.canStopFinancially(db, order), "已有财务流水或聚水潭发货、关联单据的订单不能取消");
      if (record == null || NO_ACTIVE_APPROVAL.contains(record.path("status").asText())) {
        if (queued(record)) completeWithdrawal(record);
        cancelOrder(state, order, actor.name());
        return new Cancellation(cancelResult(state, record), null, false);
      }
      if (record.path("status").asText().equals("APPROVED"))
        throw new ApiException(409, "飞书审批已通过，订单无法取消");
      if (!record.path("status").asText().equals("PENDING") || !hasInstance(record))
        throw new ApiException(409, "飞书审批正在发起或结果待核对，请刷新审批状态后重试");
      cancellationOpenId(record, actor);
      if (record.path("cancelLeaseUntil").asLong() > System.currentTimeMillis())
        throw new ApiException(409, "正在撤回飞书审批，请稍后刷新状态");
      boolean previouslyRequested = record.hasNonNull("cancelRequestedBy");
      record.put("cancelRequestedBy", actor.name()).put("cancelAttempt", UUID.randomUUID().toString())
          .put("cancelLeaseUntil", System.currentTimeMillis() + SUBMISSION_LEASE_MS);
      store(record);
      return new Cancellation(null, record, previouslyRequested);
    });
    if (claim.result() != null) return claim.result();

    var record = claim.record();
    boolean withdrawalAttempted = false;
    try {
      var instance = matchingInstance(record);
      String status = instance.path("status").asText();
      if (status.equals("PENDING")) {
        withdrawalAttempted = true;
        client.cancel(record.path("approvalCode").asText(), record.path("instanceCode").asText(),
            record.path("openId").asText());
        instance = matchingInstance(record);
        status = instance.path("status").asText();
      }
      if (!COMPLETED.contains(status)) throw new ApiException(409, "飞书撤回结果待确认，请刷新审批状态");
      applyInstance(record, instance, false);
      if (status.equals("CANCELED")) return canceledOrder(record);
      if (status.equals("APPROVED")) throw new ApiException(409, "飞书审批已通过，订单无法取消");
      throw new ApiException(409, "飞书审批状态已变化，请刷新订单后重试取消");
    } catch (FeishuApprovalClient.WithdrawalDenied failure) {
      withdrawalAttempted = false;
      throw failure;
    } finally {
      releaseCancellation(record, withdrawalAttempted || claim.previouslyRequested());
    }
  }

  private void cancellationOpenId(JsonNode record, Actor actor) {
    require(client.identityReady(), "飞书审批尚未配置完成，需先确认审批状态");
    String openId = openId(actor);
    if (openId.isEmpty() || !openId.equals(record.path("openId").asText()))
      throw new ApiException(403, "请由原发起人使用已绑定的飞书账号取消订单");
  }

  private ObjectNode canceledOrder(ObjectNode record) {
    return tx.execute(transaction -> {
      String orderId = record.path("orderId").asText();
      var state = db.state(true);
      var order = approvalOrder(state, orderId);
      var current = load(orderId, true);
      if (current == null || !record.path("instanceCode").equals(current.path("instanceCode"))
          || !CANCELED_ORDER.equals(order.path("status").asText()))
        throw new ApiException(409, "飞书审批状态已变化，请刷新订单");
      return cancelResult(state, current);
    });
  }

  private void releaseCancellation(ObjectNode record, boolean keepRequest) {
    tx.executeWithoutResult(transaction -> {
      var current = load(record.path("orderId").asText(), true);
      if (current == null || !record.path("cancelAttempt").equals(current.path("cancelAttempt"))) return;
      current.remove(List.of("cancelAttempt", "cancelLeaseUntil"));
      if (!keepRequest) current.remove("cancelRequestedBy");
      store(current);
    });
  }

  private ObjectNode cancelResult(JsonNode state, ObjectNode record) {
    var response = db.object();
    response.set("state", state);
    response.set("approval", record == null ? null : publicRecord(record).put("canCancel", false));
    return response;
  }

  private void cancelOrder(JsonNode state, ObjectNode order, String user) {
    require(BusinessService.canStopFinancially(db, order), "订单已出现财务流水或聚水潭关联，不能取消");
    updateOrderStatus(state, order, CANCELED_ORDER);
    db.audit(user, "取消" + order.path("type").asText(), db.object().put("type", "ORDER_CANCELED").put("source", "CRM")
        .put("orderId", order.path("id").asText()));
  }

  private static boolean unpaid(JsonNode order) {
    try {
      return new BigDecimal(order.path("paid").asText("0")).signum() == 0;
    } catch (NumberFormatException failure) {
      return false;
    }
  }

  private void completeWithdrawal(ObjectNode record) {
    record.put("status", "CANCELED");
    record.remove(List.of("cancelRequestedBy", "cancelAttempt", "cancelLeaseUntil", "form", "message"));
    store(record);
  }

  @Scheduled(initialDelay = 45000, fixedDelay = 60000)
  void poll() {
    if (!client.identityReady()) return;
    for (var row : db.rows("""
        SELECT payload FROM feishu_order_approvals
        WHERE status IN ('QUEUED','PENDING','UNKNOWN')
           OR (status='SUBMITTING' AND CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.leaseUntil')) AS UNSIGNED) <= ?)
        ORDER BY updated_at,order_id LIMIT 10
        """, System.currentTimeMillis())) {
      var record = (ObjectNode) db.parse(row.get("payload").toString());
      try {
        if (queued(record) || (expired(record) && record.path("automatic").asBoolean()))
          dispatchAutomatic(record.path("orderId").asText());
        else if (recoverable(record)) recover(record);
        else refresh(record);
      } catch (ApiException failure) {
        defer(record);
        LOG.warn("Unable to refresh Feishu approval for order {}: {}", record.path("orderId").asText(), failure.status());
      }
    }
  }

  private ObjectNode recover(ObjectNode record) {
    require(client.identityReady(), "飞书审批尚未配置完成");
    var uuid = record.path("uuid").asText();
    JsonNode instance;
    try {
      instance = client.instance(uuid);
    } catch (FeishuApprovalClient.NotFound ignored) {
      defer(record);
      return record;
    }
    String instanceCode = instance.path("instance_code").asText();
    require(!instanceCode.isBlank() && uuid.equalsIgnoreCase(instance.path("uuid").asText())
        && record.path("approvalCode").asText().equals(instance.path("approval_code").asText())
        && record.path("openId").asText().equals(instance.path("open_id").asText()),
        "飞书审批实例与 CRM 订单不匹配");
    return applyInstance(record, instance, true);
  }

  private ObjectNode refresh(ObjectNode record) {
    if (!record.path("status").asText().equals("PENDING")) return record;
    var instance = matchingInstance(record);
    if (!COMPLETED.contains(instance.path("status").asText())) {
      defer(record);
      return record;
    }
    return applyInstance(record, instance, false);
  }

  private JsonNode matchingInstance(ObjectNode record) {
    require(client.identityReady(), "飞书审批尚未配置完成");
    String instanceCode = record.path("instanceCode").asText();
    JsonNode instance = client.instance(instanceCode);
    require(instanceCode.equals(instance.path("instance_code").asText())
        && record.path("approvalCode").asText().equals(instance.path("approval_code").asText())
        && (!instance.hasNonNull("open_id") || instance.path("open_id").asText().isEmpty()
            || record.path("openId").asText().equals(instance.path("open_id").asText()))
        && (!instance.hasNonNull("uuid") || instance.path("uuid").asText().isEmpty()
            || record.path("uuid").asText().equalsIgnoreCase(instance.path("uuid").asText())),
        "飞书审批实例与 CRM 订单不匹配");
    return instance;
  }

  private ObjectNode applyInstance(ObjectNode record, JsonNode instance, boolean recovered) {
    String instanceCode = instance.path("instance_code").asText();
    String result = instance.path("status").asText();
    return tx.execute(transaction -> {
      String orderId = record.path("orderId").asText();
      var state = db.state(true);
      var current = load(orderId, true);
      require(current != null, "未找到飞书审批记录");
      if (recovered) {
        if (!recoverable(current) || !record.path("uuid").equals(current.path("uuid"))) return current;
        current.put("instanceCode", instanceCode);
        current.remove(List.of("attempt", "leaseUntil", "form", "message"));
      } else if (!instanceCode.equals(current.path("instanceCode").asText())
          || !current.path("status").asText().equals("PENDING")) return current;
      var order = approvalOrder(state, orderId);
      require(SUBMITTABLE.contains(order.path("status").asText()), "CRM 订单状态已变化，请核对后处理");
      boolean completed = COMPLETED.contains(result);
      if (result.equals("CANCELED") && current.hasNonNull("cancelRequestedBy")) {
        if (BusinessService.canStopFinancially(db, order)) {
          cancelOrder(state, order, current.path("cancelRequestedBy").asText());
          completeWithdrawal(current);
          return current;
        }
        current.put("message", "飞书审批已撤回，但订单出现财务流水或聚水潭关联，未取消订单，请核对后处理");
      }
      String orderStatus = result.equals("APPROVED") ? "已批准" : completed ? "草稿" : "审批中";
      if (!order.path("status").asText().equals(orderStatus)) updateOrderStatus(state, order, orderStatus);
      current.put("status", completed ? result : "PENDING");
      if (completed) current.remove(List.of("cancelRequestedBy", "cancelAttempt", "cancelLeaseUntil"));
      if (!BusinessService.isTaxDeclaration(order)) {
        if ("APPROVED".equals(result)) JushuitanCreditPushPolicy.enqueue(current, order);
        JushuitanCreditPushService.registerLegacy(db, current);
      }
      store(current);
      if ("APPROVED".equals(result) && BusinessService.isTaxDeclaration(order))
        Objects.requireNonNull(taxTransfers, "Tax transfer service").enqueueApproved(state, order, current);
      if (completed) db.audit("飞书审批", approvalAudit(result, order.path("type").asText()) + "：" + OrderNumbers.display(order));
      return current;
    });
  }

  private static String approvalAudit(String result, String orderType) {
    return orderType + switch (result) {
      case "APPROVED" -> "审批通过";
      case "REJECTED" -> "审批拒绝";
      case "CANCELED" -> "审批撤回";
      default -> "审批已删除";
    };
  }

  private void defer(JsonNode record) {
    db.jdbc().update("""
        UPDATE feishu_order_approvals SET updated_at=CURRENT_TIMESTAMP(3)
        WHERE order_id=? AND instance_code <=> ? AND status=?
        """, record.path("orderId").asText(), hasInstance(record) ? record.path("instanceCode").asText() : null,
        record.path("status").asText());
  }

  private static void collectParticipants(JsonNode node, Set<String> ids) {
    if (node.isObject()) {
      if (!node.path("open_id").asText().isBlank()) ids.add(node.path("open_id").asText());
      node.elements().forEachRemaining(child -> collectParticipants(child, ids));
    } else if (node.isArray()) node.forEach(child -> collectParticipants(child, ids));
  }

  private String openId(Actor actor) {
    var rows = db.rows("SELECT open_id FROM feishu_identities WHERE app_id=? AND user_name=?",
        client.appId(), actor.name());
    return rows.isEmpty() ? "" : rows.getFirst().get("open_id").toString();
  }

  private ObjectNode load(String orderId, boolean lock) {
    var rows = db.rows(SELECT + (lock ? " FOR UPDATE" : ""), orderId);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  private void store(ObjectNode record) {
    record.put("updatedAt", CrmRepository.now());
    db.jdbc().update("""
        INSERT INTO feishu_order_approvals(order_id,status,instance_code,payload) VALUES(?,?,?,?)
        ON DUPLICATE KEY UPDATE status=VALUES(status),instance_code=VALUES(instance_code),
          payload=VALUES(payload),updated_at=CURRENT_TIMESTAMP(3)
        """, record.path("orderId").asText(), record.path("status").asText(),
        hasInstance(record) ? record.path("instanceCode").asText() : null, db.encode(record));
  }

  // Check both the current order and the frozen payload used for retries and recovery.
  private static void requireVisibleApproval(JsonNode order, JsonNode record, Actor actor) {
    if (order != null) TaxOrderAccess.requireVisible(order, actor);
    if (record != null) TaxOrderAccess.requireVisible(record.path("orderSnapshot"), actor);
  }

  private static JsonNode findOrder(JsonNode state, String orderId) {
    for (var order : state.path("orders"))
      if (orderId.equals(order.path("id").asText())) return order;
    return null;
  }

  private static ObjectNode approvalOrder(JsonNode state, String orderId) {
    var order = findOrder(state, orderId);
    if (order != null && APPROVAL_TYPES.contains(order.path("type").asText()) && !order.hasNonNull("deletedAt"))
      return (ObjectNode) order;
    throw new ApiException(404, "未找到可发起审批的销售订单、海外提货单或预收款");
  }

  private void updateOrderStatus(JsonNode state, ObjectNode order, String status) {
    var before = order.deepCopy();
    order.put("status", status).put("updated", LocalDateTime.now(SHANGHAI).format(ORDER_TIME));
    ((ObjectNode) state).put("revision", state.path("revision").asLong() + 1);
    db.state(state);
    if (DashboardService.reportableSale(before) || DashboardService.reportableSale(order))
      db.publish(new SalesTargetUpdates.Changed());
    var detail = db.object().put("type", "ORDER_CHANGE").put("source", "FEISHU_APPROVAL")
        .put("orderId", order.path("id").asText()).put("recordId", order.path("id").asText());
    detail.set("before", before);
    detail.set("after", order.deepCopy());
    detail.putArray("changes").addObject().put("field", "status").set("before", before.path("status"));
    ((ObjectNode) detail.path("changes").get(0)).set("after", order.path("status"));
    db.audit("飞书审批", "同步订单审批状态", detail);
  }

  private void preserveHistory(JsonNode previous, ObjectNode next) {
    if (previous == null) return;
    ArrayNode history = previous.path("history").isArray()
        ? (ArrayNode) previous.path("history").deepCopy() : mapper.createArrayNode();
    var entry = publicRecord(previous);
    entry.remove(List.of("history", "retryVersion"));
    history.add(entry);
    next.set("history", history);
  }

  private ObjectNode publicRecord(JsonNode record) {
    String status = expired(record) ? "UNKNOWN" : record.path("status").asText();
    var result = db.object().put("orderId", record.path("orderId").asText()).put("status", status);
    for (var field : List.of("instanceCode", "message", "createdAt", "updatedAt", "history", "nativeModification", "nativeModificationPending"))
      if (record.hasNonNull(field)) result.set(field, record.path(field));
    var latestPush = JushuitanCreditPushService.summary(db, record.path("orderId").asText());
    if (latestPush != null) result.set("creditPush", latestPush);
    else if (record.path("creditPush").isObject()) result.set("creditPush", JushuitanCreditPushPolicy.summary(record.path("creditPush")));
    if (record.hasNonNull("cancelRequestedBy")) result.put("cancelPending", true);
    if (RESUBMITTABLE.contains(status) && !record.path("uuid").asText().isBlank())
      result.put("retryVersion", record.path("uuid").asText());
    return result;
  }

  private static boolean hasInstance(JsonNode record) {
    return record != null && !record.path("instanceCode").asText().isEmpty();
  }

  private static boolean evidenceOrderMatches(JsonNode record, JsonNode order) {
    if (order == null) return false;
    var snapshot = record.path("orderSnapshot");
    if (!snapshot.isObject()) return false;
    for (String field : List.of("id", "type", "customerId", "customer", "owner", "items", "total", "method", "note", "attachments", "approvalDraft", "paymentDetails", "taxDeclaration"))
      if (!snapshot.path(field).equals((left, right) -> left.isNumber() && right.isNumber()
          ? left.decimalValue().compareTo(right.decimalValue()) : left.equals(right) ? 0 : 1, order.path(field))) return false;
    return true;
  }

  private static boolean queued(JsonNode record) {
    return record != null && record.path("status").asText().equals("QUEUED");
  }

  private static boolean reuseSubmission(JsonNode record, boolean retryOriginal) {
    if (record == null) return false;
    String status = record.path("status").asText();
    return queued(record) || (status.equals("SUBMITTING") && !expired(record))
        || status.equals("PENDING") || status.equals("APPROVED")
        || (!retryOriginal && recoverable(record));
  }

  private static void requireSubmissionVersion(JsonNode record, JsonNode input, boolean retryOriginal) {
    var version = input.path(retryOriginal ? "originalVersion" : "retryVersion");
    if (record == null && !retryOriginal && (version.isMissingNode() || (version.isTextual() && version.asText().isBlank())))
      return;
    if (record != null && (retryOriginal ? recoverable(record) || FeishuApprovalEvidence.retryable(record) : RESUBMITTABLE.contains(record.path("status").asText()))) {
      String uuid = record.path("uuid").asText();
      if (version.isTextual() && !uuid.isBlank() && uuid.equals(version.asText())) return;
    }
    throw new ApiException(409, SUBMISSION_CHANGED);
  }

  private static boolean expired(JsonNode record) {
    return record.path("status").asText().equals("SUBMITTING")
        && record.path("leaseUntil").asLong() <= System.currentTimeMillis();
  }

  private static boolean recoverable(JsonNode record) {
    return record != null && (record.path("status").asText().equals("UNKNOWN") || expired(record));
  }

  private record Readiness(boolean ready, String message, long expiresAt, JsonNode definition) {}
  private record Submission(ObjectNode record, String attempt, boolean retry) {}
  private record Cancellation(ObjectNode result, ObjectNode record, boolean previouslyRequested) {}
}
