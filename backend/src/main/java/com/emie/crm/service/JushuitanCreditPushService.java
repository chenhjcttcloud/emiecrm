package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A durable order-owned outbox; Feishu approval and ERP execution keep independent lifecycles. */
@Service
public class JushuitanCreditPushService {
  public record Submission(String orderId, String soId, String approvalUuid, String instanceCode,
      String environment, JsonNode orderSnapshot, JsonNode products, JsonNode input, String attemptId,
      int policyVersion, String trigger, String submissionId) {
    public Submission(String orderId, String soId, String approvalUuid, String instanceCode,
        String environment, JsonNode orderSnapshot, JsonNode products, JsonNode input, String attemptId) {
      this(orderId, soId, approvalUuid, instanceCode, environment, orderSnapshot, products, input, attemptId,
          JushuitanCreditPushPolicy.VERSION, "APPROVAL_RESULT", "");
    }
  }

  public interface Transport {
    /** Explicit capability gate: an unconfirmed credit-order contract must remain disabled. */
    default boolean ready() { return false; }
    default String unavailableMessage() { return "聚水潭账期推送能力尚未启用，订单审批及真实收款状态已保留"; }
    JsonNode push(Submission submission);
    /** Must query the original identity. It must not blindly create or resend an order. */
    default JsonNode reconcile(Submission submission) { return null; }
  }

  /** Only throw this when no upstream write has been attempted. */
  public static final class Blocked extends RuntimeException {
    public Blocked(String message) { super(message); }
  }

  private static final Logger LOG = LoggerFactory.getLogger(JushuitanCreditPushService.class);
  private static final long LEASE_MS = 120000;
  private static final long RECHECK_MS = 60000;
  private static final String SELECT = "SELECT payload FROM jst_credit_pushes WHERE order_id=?";
  private static final String APPROVAL_SELECT = "SELECT payload FROM feishu_order_approvals WHERE order_id=?";
  private static final Set<String> ACCEPTED = Set.of("ACCEPTED", "PARTIAL", "SHIPPED", "EXCEPTION", "CANCELLED");
  private final CrmRepository db;
  private final TransactionTemplate tx;
  private final ObjectProvider<Transport> transports;
  private final String environment;

  public JushuitanCreditPushService(CrmRepository db, PlatformTransactionManager manager,
      ObjectProvider<Transport> transports, @Value("${CRM_JST_ENV:sandbox}") String environment) {
    this.db = db;
    this.tx = new TransactionTemplate(manager);
    this.transports = transports;
    this.environment = environment;
  }

  public List<ObjectNode> list(Actor actor) {
    actor.require("business.read");
    var visible = actor.shopRestricted() ? TaxOrderAccess.visibleIds(db.state(false), actor) : Set.<String>of();
    return db.rows("SELECT payload FROM jst_credit_pushes ORDER BY updated_at DESC,order_id")
        .stream().map(row -> db.parse(row.get("payload").toString()))
        .filter(task -> !actor.shopRestricted() || (visible.contains(task.path("orderId").asText())
            && JushuitanOrderAccess.taskAllowed(task, actor)))
        .map(JushuitanCreditPushPolicy::summary).toList();
  }

  /** Called while the enclosing CRM/Feishu submission transaction holds the state lock. */
  static void registerSubmission(CrmRepository db, JsonNode approval, JsonNode order, JsonNode products, String environment) {
    registerSubmission(db, approval, order, products, environment, false);
  }

  static void registerSubmission(CrmRepository db, JsonNode approval, JsonNode order, JsonNode products, String environment,
      boolean preapproval) {
    if (!JushuitanCreditPushPolicy.optedIn(order)) return;
    LegacyHistoryPolicy.requireShipmentReady(db, order);
    require("审批中".equals(order.path("status").asText()), "请正式提交销售订单后推送聚水潭，草稿不会推送");
    var rows = db.rows(SELECT + " FOR UPDATE", order.path("id").asText());
    if (!rows.isEmpty()) {
      var existing = (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
      require(!existing.has("preStage") || !existing.path("attempted").asBoolean(),
          "审批前已发送聚水潭，请先核对原单并通过修改订单生成新单号");
      if (existing.has("preStage")) {
        existing.remove("preStage");
        existing.put("status", "PAUSED");
      }
      require(environment.equals(existing.path("environment").asText())
          && JushuitanCreditPushPolicy.sameApprovedContents(existing.path("orderSnapshot"), order),
          "该订单已有聚水潭推送任务，客户、商品、金额及发货资料不能重提修改；请核对原ERP单");
      if ("PAUSED".equals(existing.path("status").asText()) && existing.path("attempted").isBoolean()
          && !existing.path("attempted").asBoolean()) {
        existing.put("status", "WAITING_APPROVAL").put("message", "等待飞书审批通过后推送聚水潭")
            .put("nextAttemptAt", 0).put("updatedAt", CrmRepository.now());
        existing.remove(List.of("attemptId", "leaseUntil"));
        db.jdbc().update("UPDATE jst_credit_pushes SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?",
            db.encode(existing), order.path("id").asText());
      }
      return;
    }
    require(db.rows("SELECT order_id FROM jst_shipments WHERE order_id=?", order.path("id").asText()).isEmpty()
        && db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=?", order.path("id").asText()).isEmpty(),
        "该订单已有聚水潭记录，不能因重新提交审批另建ERP单");
    var task = JushuitanCreditPushPolicy.intentForSubmission(approval, order,
        JushuitanCreditPushPolicy.products(order, products), environment);
    task.put("status", "WAITING_APPROVAL").put("message", "等待飞书审批通过后推送聚水潭");
    if (preapproval) task.put("preStage", "NEW").put("status", "PRE_APPROVAL")
        .put("message", "等待飞书受理后预推聚水潭待付款单");
    OrderRevisionService.registerTask(db, task, order);
    db.jdbc().update("INSERT INTO jst_credit_pushes(order_id,payload) VALUES(?,?)", task.path("orderId").asText(), db.encode(task));
  }

  /** Legacy approval recognition copies only its existing v1 intent, never upgrades its trigger. */
  static void registerLegacy(CrmRepository db, JsonNode approval) {
    var task = approval.path("creditPush");
    if (task.isObject() && task.path("policyVersion").asInt() == JushuitanCreditPushPolicy.VERSION)
      db.jdbc().update("INSERT IGNORE INTO jst_credit_pushes(order_id,payload) VALUES(?,?)", approval.path("orderId").asText(), db.encode(task));
  }

  static ObjectNode summary(CrmRepository db, String orderId) {
    var rows = db.rows(SELECT, orderId);
    return rows.isEmpty() ? null : JushuitanCreditPushPolicy.summary(db.parse(rows.getFirst().get("payload").toString()));
  }

  /** Internal, single-config authorization path. It does not impersonate a CRM user or bypass HTTP authentication. */
  ObjectNode bootstrap(JushuitanCreditPushBootstrap.Authorization authorization, JsonNode instance) {
    return tx.execute(transaction -> {
      var state = db.state(true);
      var rows = db.rows("SELECT status,instance_code,payload FROM feishu_order_approvals WHERE order_id=? FOR UPDATE", authorization.orderId());
      require(rows.size() == 1 && "APPROVED".equals(rows.getFirst().get("status"))
          && authorization.instanceCode().equals(rows.getFirst().get("instance_code")), "单次授权对应的审批记录尚未真实批准");
      var approval = (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
      var existingTask = load(authorization.orderId(), true);
      require(existingTask == null || existingTask.path("policyVersion").asInt() == JushuitanCreditPushPolicy.VERSION,
          "订单已绑定并行提交任务，不能通过旧审批补推授权修改");
      if (existingTask != null) approval.set("creditPush", existingTask);
      var order = order(state, authorization.orderId());
      requireApproved(approval, order);
      require(authorization.orderId().equals(approval.path("orderId").asText())
          && authorization.approvalUuid().equals(approval.path("uuid").asText())
          && authorization.instanceCode().equals(approval.path("instanceCode").asText()), "单次授权与当前审批绑定不一致");
      require("APPROVED".equals(instance.path("status").asText())
          && authorization.instanceCode().equals(instance.path("instance_code").asText())
          && authorization.approvalUuid().equalsIgnoreCase(instance.path("uuid").asText())
          && !approval.path("approvalCode").asText().isBlank()
          && approval.path("approvalCode").asText().equals(instance.path("approval_code").asText())
          && !approval.path("openId").asText().isBlank()
          && approval.path("openId").asText().equals(instance.path("open_id").asText()), "单次授权未通过飞书原生审批核验");
      require(JushuitanCreditPushPolicy.sameApprovedContents(approval.path("orderSnapshot"), order), "当前订单与真实审批快照不一致");
      JsonNode shipping = authorization.recipient() == null ? null : JushuitanCreditPushBootstrap.shippingRecipient(authorization.recipient());
      var snapshotDraft = approval.path("orderSnapshot").path("approvalDraft");
      if (shipping != null) require(authorization.expectedOriginalAddress() != null
          && authorization.expectedOriginalAddress().equals(snapshotDraft.path("recipientAddress").asText().strip()), "收货补充授权与原审批地址不一致");
      ObjectNode push;
      boolean existingAuthorization = false;
      // Restarts reuse the original immutable intent even after actual receipts legitimately change paid.
      if (approval.path("creditPush").isObject()) {
        var existing = (ObjectNode) approval.path("creditPush");
        require(authorization.shopId().equals(JushuitanCreditPushPolicy.identifier(existing.path("input").path("shopId")))
            && JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(existing.path("accountingMode").asText())
            && environment.equals(existing.path("environment").asText()), "既有推单意图与授权店铺、环境或口径不一致");
        if (shipping == null) return JushuitanCreditPushPolicy.summary(existing);
        var previous = existing.path("shippingAddressAuthorization");
        if (previous.isObject()) {
          require(authorization.authorizationId().equals(previous.path("authorizationId").asText())
              && shipping.equals(previous.path("after")) && address(existing.path("input").path("recipient")).equals(shipping),
              "该推单已绑定其他收货补充授权，不能修改冻结资料");
          return JushuitanCreditPushPolicy.summary(existing);
        }
        require(!existing.path("attempted").asBoolean() && !"SUBMITTING".equals(existing.path("status").asText())
            && !existing.hasNonNull("oId"), "推单已尝试发送，不能通过启动授权修改冻结收货资料");
        existingAuthorization = existing.hasNonNull("authorizationId");
        push = existing.deepCopy();
      } else {
        approval.put("creditPushPolicyVersion", JushuitanCreditPushPolicy.VERSION).put("creditPushEnvironment", environment)
            .put("creditPushAccountingMode", JushuitanCreditPushPolicy.ACCOUNTING_MODE);
        var products = JushuitanCreditPushPolicy.products(order, state.path("products"));
        approval.set("creditPushProducts", products);
        push = JushuitanCreditPushPolicy.intent(approval, approval.path("orderSnapshot"), products, environment);
      }
      require(JushuitanCreditPushBootstrap.money(order.path("total")).compareTo(authorization.expectedTotal()) == 0
          && JushuitanCreditPushBootstrap.money(order.path("paid")).compareTo(authorization.expectedPaid()) == 0,
          "当前订单金额已变化，单次补推授权不再适用");
      require(db.rows("SELECT order_id FROM jst_shipments WHERE order_id=?", authorization.orderId()).isEmpty()
          && db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=?", authorization.orderId()).isEmpty(),
          "该订单已有关联聚水潭记录，不能通过单次授权另建订单");
      var details = db.object().put("shopId", authorization.shopId());
      JushuitanCreditPushPolicy.supplement(push, details);
      ObjectNode shippingAuthorization = null;
      if (shipping != null) {
        shippingAuthorization = db.object().put("authorizationId", authorization.authorizationId()).put("authorizedAt", CrmRepository.now());
        shippingAuthorization.set("before", address(push.path("input").path("recipient")));
        shippingAuthorization.set("after", shipping.deepCopy());
        var recipient = (ObjectNode) push.path("input").path("recipient");
        shipping.properties().forEach(field -> recipient.set(field.getKey(), field.getValue().deepCopy()));
        push.set("shippingAddressAuthorization", shippingAuthorization);
        JushuitanCreditPushPolicy.validateIntent(push);
      }
      push.put("authorizationId", authorization.authorizationId()).put("authorizationSource", "EXPLICIT_USER_ONE_ORDER")
          .put("authorizedAt", CrmRepository.now()).put("nextAttemptAt", 0);
      approval.set("creditPush", push); storeLegacy(approval);
      var audit = db.object().put("type", "JST_CREDIT_ONE_ORDER_AUTHORIZED").put("authorizationId", authorization.authorizationId())
          .put("orderId", authorization.orderId()).put("approvalUuid", authorization.approvalUuid())
          .put("instanceCode", authorization.instanceCode()).put("shopId", authorization.shopId())
          .put("accountingMode", JushuitanCreditPushPolicy.ACCOUNTING_MODE)
          .put("expectedTotal", authorization.expectedTotal().toPlainString()).put("expectedPaid", authorization.expectedPaid().toPlainString());
      if (shippingAuthorization != null) audit.set("shippingAddressAuthorization", shippingAuthorization.deepCopy());
      if (existingAuthorization) audit.put("type", "JST_CREDIT_SHIPPING_AUTHORIZED");
      db.audit("system:explicit-one-order-authorization", "按用户单次明确授权补推账期订单：" + OrderNumbers.display(order), audit);
      return JushuitanCreditPushPolicy.summary(push);
    });
  }

  private static ObjectNode address(JsonNode recipient) {
    var result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    for (String field : List.of("province", "city", "district", "address")) result.put(field, recipient.path(field).asText().strip());
    return result;
  }

  /** Explicitly prepare one approved historical order. Never enumerate or backfill approved orders. */
  public ObjectNode prepare(String orderId, JsonNode details, Actor actor) {
    actor.require("business.read"); actor.require("business.write"); actor.require("order.approve");
    require(details.path("creditFulfillment").isBoolean() && details.path("creditFulfillment").booleanValue(), "请明确确认按账期推送聚水潭");
    require(JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(details.path("accountingMode").asText()), "请明确确认ERP按账期挂账（非实收）放行，CRM实收保持真实");
    var result = tx.execute(transaction -> {
      var state = db.state(true);
      var task = load(orderId, true);
      var order = order(state, orderId);
      TaxOrderAccess.requireVisible(order, actor);
      if (actor.shopRestricted() && details.has("shopId"))
        actor.scope().requireShop(JushuitanCreditPushPolicy.identifier(details.path("shopId")));
      if (task != null && !task.at("/input/shopId").asText("").isBlank())
        JushuitanOrderAccess.requireTask(task, actor);
      LegacyHistoryPolicy.requireShipmentReady(db, order);
      if (task != null && JushuitanCreditPushPolicy.isParallelJob(task)) {
        require(!task.has("preStage"), "预推订单由系统自动核对");
        require(eligible(task, order), "订单提交资料已变化，请核对原聚水潭任务");
        if (task.path("attempted").asBoolean() || ACCEPTED.contains(task.path("status").asText())
            || "SUBMITTING".equals(task.path("status").asText())) {
          JushuitanOrderAccess.requireTask(task, actor);
          return JushuitanCreditPushPolicy.summary(task);
        }
        JushuitanCreditPushPolicy.supplement(task, details);
        JushuitanOrderAccess.requireTask(task, actor);
        task.put("updatedAt", CrmRepository.now()).put("nextAttemptAt", 0); store(task);
        db.audit(actor.name(), "补齐原订单推单资料：" + OrderNumbers.display(order));
        return JushuitanCreditPushPolicy.summary(task);
      }
      var approval = loadApproval(orderId, true);
      requireApproved(approval, order);
      if (task != null) approval.set("creditPush", task);
      var old = approval.path("creditPush");
      if (old.isObject() && !old.at("/input/shopId").asText("").isBlank())
        JushuitanOrderAccess.requireTask(old, actor);
      if (old.isObject() && (old.path("attempted").asBoolean()
          || ACCEPTED.contains(old.path("status").asText()) || "SUBMITTING".equals(old.path("status").asText()))) {
        JushuitanOrderAccess.requireTask(old, actor);
        return JushuitanCreditPushPolicy.summary(old);
      }
      require(JushuitanCreditPushPolicy.sameApprovedContents(approval.path("orderSnapshot"), order), "当前订单与审批快照不一致，不能补推");
      ObjectNode push;
      if (old.isObject()) push = old.deepCopy();
      else {
        require(db.rows("SELECT order_id FROM jst_shipments WHERE order_id=?", orderId).isEmpty(), "该订单已有聚水潭记录，请通过发货详情核对，不能重复补推");
        require(db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=?", orderId).isEmpty(), "该订单已关联聚水潭销售单，不能重复补推");
        approval.put("creditPushPolicyVersion", JushuitanCreditPushPolicy.VERSION).put("creditPushEnvironment", environment);
        approval.put("creditPushAccountingMode", JushuitanCreditPushPolicy.ACCOUNTING_MODE);
        var products = JushuitanCreditPushPolicy.products(order, state.path("products"));
        approval.set("creditPushProducts", products);
        push = JushuitanCreditPushPolicy.intent(approval, approval.path("orderSnapshot"), products, environment);
      }
      JushuitanCreditPushPolicy.supplement(push, details);
      JushuitanOrderAccess.requireTask(push, actor);
      push.put("updatedAt", CrmRepository.now()).put("nextAttemptAt", 0);
      approval.set("creditPush", push); storeLegacy(approval);
      db.audit(actor.name(), "补齐账期推单资料：" + OrderNumbers.display(order));
      return JushuitanCreditPushPolicy.summary(push);
    });
    return result;
  }

  public ObjectNode retry(String orderId, Actor actor) {
    actor.require("business.read"); actor.require("business.write"); actor.require("order.approve");
    return tx.execute(transaction -> {
      var state = db.state(true);
      JushuitanOrderAccess.requireOrder(state, orderId, actor);
      var push = load(orderId, true);
      JushuitanOrderAccess.requireTask(push, actor);
      require(push != null, "该订单没有账期推单意图，请先确认补推资料");
      require(!push.has("preStage"), "预推订单由系统自动核对");
      String status = push.path("status").asText();
      if (ACCEPTED.contains(status) || ("SUBMITTING".equals(status) && push.path("leaseUntil").asLong() > System.currentTimeMillis()))
        return JushuitanCreditPushPolicy.summary(push);
      boolean reconcile = needsReconciliation(push, linkedShipment(orderId));
      require(reconcile ? reconcilable(push, order(state, orderId)) : eligible(push, order(state, orderId)),
          approvalStopped(push) ? "飞书审批已驳回或撤回，ERP新推送已停止；请修改并重新提交" : "原订单推单资料或授权已变化，请先核对原任务");
      if (reconcile)
        push.put("status", "UNKNOWN").put("message", "正在核对原聚水潭单号，不会另建订单");
      else {
        JushuitanCreditPushPolicy.validateIntent(push);
        if ("QUEUED".equals(push.path("status").asText())) push.put("message", "等待沿用原单号重试账期推送");
      }
      push.put("nextAttemptAt", 0).put("updatedAt", CrmRepository.now());
      push.remove(List.of("attemptId", "leaseUntil"));
      store(push);
      return JushuitanCreditPushPolicy.summary(push);
    });
  }

  /** Renew immediately before an upstream write; a stale validator must not send after losing its lease. */
  public boolean renew(Submission submission) {
    return Boolean.TRUE.equals(tx.execute(transaction -> {
      var state = db.state(true);
      var task = load(submission.orderId(), true);
      if (!matches(task, submission) || !eligible(task, order(state, submission.orderId()))
          || !environment.equals(submission.environment())
          || !environment.equals(task.path("environment").asText())) return false;
      task.put("leaseUntil", System.currentTimeMillis() + LEASE_MS);
      store(task);
      return true;
    }));
  }

  @Scheduled(initialDelay = 35000, fixedDelayString = "${CRM_JST_CREDIT_PUSH_POLL_MS:15000}")
  void poll() {
    for (var row : db.rows("""
        SELECT p.order_id FROM jst_credit_pushes p LEFT JOIN jst_shipments s ON s.order_id=p.order_id
        WHERE (JSON_UNQUOTE(JSON_EXTRACT(p.payload,'$.status')) IN ('QUEUED','BLOCKED','FAILED','UNKNOWN','SUBMITTING')
          AND COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(p.payload,'$.nextAttemptAt')) AS UNSIGNED),0)<=?)
          OR (JSON_UNQUOTE(JSON_EXTRACT(p.payload,'$.status')) IN ('BLOCKED','FAILED','PAUSED')
            AND (JSON_UNQUOTE(JSON_EXTRACT(p.payload,'$.attempted'))='true'
              OR JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.upstreamAttempted'))='true')
            AND NOT (COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.upstreamAttempted')),'')='true'
              AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.confirmedRejected')),'')='true'
              AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.status')),'')='FAILED'
              AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.orderId')),'')=p.order_id
              AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.soId')),'')=COALESCE(JSON_UNQUOTE(JSON_EXTRACT(p.payload,'$.soId')),'')
              AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.payload,'$.environment')),'')=COALESCE(JSON_UNQUOTE(JSON_EXTRACT(p.payload,'$.environment')),'')))
          OR (JSON_UNQUOTE(JSON_EXTRACT(p.payload,'$.status'))='WAITING_APPROVAL'
            AND EXISTS (SELECT 1 FROM feishu_order_approvals a WHERE a.order_id=p.order_id
              AND a.status IN ('APPROVED','REJECTED','CANCELED','DELETED')))
        ORDER BY p.updated_at,p.order_id LIMIT 10
        """, System.currentTimeMillis())) {
      try { process(row.get("order_id").toString()); }
      catch (RuntimeException failure) { LOG.warn("Unable to process credit push for order {} ({})", row.get("order_id"), failure.getClass().getSimpleName()); }
    }
  }

  void process(String orderId) {
    Transport selected = null;
    boolean available = false;
    String unavailableMessage = "聚水潭账期推送尚未配置，订单审批及真实收款状态已保留";
    try {
      selected = transports.getIfAvailable();
      available = selected != null && selected.ready();
      if (selected != null) unavailableMessage = selected.unavailableMessage();
    } catch (RuntimeException failure) {
      unavailableMessage = "账期推送能力暂不可用，审批结果已保留，请稍后核对";
    }
    final Transport transport = selected;
    final boolean ready = available;
    final String unavailable = unavailableMessage;
    var claim = tx.execute(transaction -> {
      var state = db.state(true);
      var push = load(orderId, true);
      if (push == null || push.has("preStage")) return null;
      String status = push.path("status").asText();
      if (ACCEPTED.contains(status)
          || ("SUBMITTING".equals(status) && push.path("leaseUntil").asLong() > System.currentTimeMillis())) return null;
      var linked = linkedShipment(orderId);
      if (linked != null && !push.path("soId").asText().equals(linked.path("soId").asText())) {
        JushuitanCreditPushPolicy.block(push, "该订单已有其他聚水潭提交记录，请核对现有发货详情，不能另建订单");
        push.put("nextAttemptAt", Long.MAX_VALUE); store(push); return null;
      }
      boolean reconcile = needsReconciliation(push, linked);
      if (!reconcile && approvalStopped(push)) { pause(push); store(push); return null; }
      // Older submission tasks may already be queued when this policy takes effect.
      if (!reconcile && JushuitanCreditPushPolicy.isParallelJob(push)) {
        var approval = loadApproval(orderId, true);
        if (approval == null || !"APPROVED".equals(approval.path("status").asText())) {
          if (!push.path("attempted").asBoolean()) {
            push.put("status", "WAITING_APPROVAL").put("message", "等待飞书审批通过后推送聚水潭");
            store(push);
          }
          return null;
        }
        push.put("approvalUuid", approval.path("uuid").asText()).put("instanceCode", approval.path("instanceCode").asText());
      }
      // A historical failure deadline cannot suppress recovery when the external write evidence is missing.
      if (reconcile && !Set.of("UNKNOWN", "SUBMITTING").contains(status))
        push.put("status", "UNKNOWN").put("nextAttemptAt", 0).put("message", "原推单存在未确认的发送记录，正在仅查询原单号，不会另建订单");
      if (!(reconcile ? reconcilable(push, order(state, orderId)) : eligible(push, order(state, orderId)))
          || !environment.equals(push.path("environment").asText())) {
        JushuitanCreditPushPolicy.block(push, "订单审批或环境已变化，账期推送已停止，请人工核对");
        push.put("nextAttemptAt", Long.MAX_VALUE); store(push); return null;
      }
      if (push.path("nextAttemptAt").asLong() > System.currentTimeMillis()) return null;
      if (!ready) {
        if (!reconcile) JushuitanCreditPushPolicy.block(push, safe(unavailable));
        else push.put("status", "UNKNOWN").put("message", "原推单结果待核对；账期接口暂不可用，不会另建订单");
        push.put("nextAttemptAt", System.currentTimeMillis() + RECHECK_MS); store(push); return null;
      }
      if (!reconcile) {
        JushuitanCreditPushPolicy.validateIntent(push);
        if ("BLOCKED".equals(push.path("status").asText())) {
          push.put("nextAttemptAt", System.currentTimeMillis() + RECHECK_MS); store(push); return null;
        }
      }
      String attempt = UUID.randomUUID().toString();
      push.put("status", "SUBMITTING").put("attemptId", attempt).put("leaseUntil", System.currentTimeMillis() + LEASE_MS)
          .put("attempts", push.path("attempts").asInt() + 1).put("updatedAt", CrmRepository.now());
      if (!reconcile) push.put("attempted", true);
      store(push);
      return new Claim(submission(push, attempt), reconcile);
    });
    if (claim == null) return;
    try {
      var result = claim.reconcile() ? transport.reconcile(claim.submission()) : transport.push(claim.submission());
      finish(claim.submission(), result, null);
    } catch (Blocked failure) {
      finish(claim.submission(), null, claim.reconcile() ? new IllegalStateException("原推单结果仍待核对，不会另建订单") : failure);
    }
    catch (RuntimeException failure) {
      finish(claim.submission(), null, new IllegalStateException("推单结果暂未确认，请核对原单号；不会另建订单"));
    }
  }

  private void finish(Submission submission, JsonNode result, RuntimeException failure) {
    tx.executeWithoutResult(transaction -> {
      var state = db.state(true);
      var push = load(submission.orderId(), true);
      if (!matches(push, submission)) return;
      String status = result == null ? "UNKNOWN" : result.path("status").asText("UNKNOWN");
      boolean identity = result == null || ((!result.hasNonNull("soId") || submission.soId().equals(result.path("soId").asText()))
          && (!result.hasNonNull("orderId") || submission.orderId().equals(result.path("orderId").asText())));
      if (!identity) status = "UNKNOWN";
      if (failure instanceof Blocked) {
        var previous = linkedShipment(submission.orderId());
        boolean earlierWrite = previous != null && previous.path("upstreamAttempted").asBoolean();
        status = !earlierWrite ? "BLOCKED" : definitelyRejected(push, previous) ? "FAILED" : "UNKNOWN";
        push.put("attempted", earlierWrite);
      } else if (ACCEPTED.contains(status)) {
        if (submission.soId().equals(result.path("soId").asText()) && result.path("oId").isIntegralNumber()
            && result.path("oId").canConvertToLong() && result.path("oId").asLong() > 0) push.set("oId", result.path("oId"));
        else status = "UNKNOWN";
      } else if (!Set.of("FAILED", "UNKNOWN", "BLOCKED").contains(status)) status = "UNKNOWN";
      if ("BLOCKED".equals(status) && push.path("attempted").asBoolean()) status = "UNKNOWN";
      if ("FAILED".equals(status) && result != null && result.has("upstreamAttempted") && !result.path("upstreamAttempted").asBoolean())
        push.put("attempted", false);
      push.put("status", status).put("updatedAt", CrmRepository.now()).put("nextAttemptAt", System.currentTimeMillis() + RECHECK_MS);
      String message = failure == null ? result == null ? "原聚水潭推单结果待核对，不会另建订单" : result.path("message").asText()
          : failure.getMessage();
      if (message == null) message = "";
      if (!identity) message = "聚水潭回传单号与原意图不一致，请核对原单；不会另建订单";
      push.put("message", safe(message.isBlank() ? ACCEPTED.contains(status) ? "聚水潭已接收账期订单" : "原推单结果待核对，请稍后同步" : message));
      push.remove(List.of("attemptId", "leaseUntil"));
      // A definite failure requires an explicit retry; UNKNOWN is reconciled, never resent blindly.
      if ("FAILED".equals(status)) push.put("nextAttemptAt", Long.MAX_VALUE);
      if (Set.of("BLOCKED", "FAILED").contains(status) && approvalStopped(push)
          && (!push.path("attempted").asBoolean() || definitelyRejected(push, linkedShipment(submission.orderId())))) pause(push);
      store(push);
      if (ACCEPTED.contains(status)) {
        try { OrderNumberService.adoptRevisionNumber(db, state, push); }
        catch (ApiException failureToAdopt) { LOG.warn("Unable to display confirmed revision number for order {}: {}", submission.orderId(), failureToAdopt.getMessage()); }
      }
    });
  }

  private Submission submission(JsonNode push, String attempt) {
    return new Submission(push.path("orderId").asText(), push.path("soId").asText(), push.path("approvalUuid").asText(),
        push.path("instanceCode").asText(), push.path("environment").asText(), push.path("orderSnapshot").deepCopy(),
        push.path("products").deepCopy(), push.path("input").deepCopy(), attempt, push.path("policyVersion").asInt(),
        push.path("trigger").asText("APPROVAL_RESULT"), push.path("submissionId").asText());
  }

  private boolean matches(JsonNode task, Submission submission) {
    if (task == null || task.path("policyVersion").asInt() != submission.policyVersion()
        || !submission.orderId().equals(task.path("orderId").asText())
        || !submission.environment().equals(task.path("environment").asText())
        || !submission.attemptId().equals(task.path("attemptId").asText())
        || !submission.soId().equals(task.path("soId").asText())
        || !JushuitanOrderIdentity.valid(task.path("soId").asText(), task.path("orderSnapshot"))
        || !"SUBMITTING".equals(task.path("status").asText())) return false;
    if (JushuitanCreditPushPolicy.isParallelJob(task))
      return JushuitanCreditPushPolicy.SUBMISSION_TRIGGER.equals(submission.trigger())
          && submission.submissionId().equals(task.path("submissionId").asText());
    var approval = loadApproval(submission.orderId(), true);
    return task.path("policyVersion").asInt() == JushuitanCreditPushPolicy.VERSION && approval != null
        && submission.approvalUuid().equals(approval.path("uuid").asText())
        && submission.instanceCode().equals(approval.path("instanceCode").asText());
  }

  private boolean eligible(JsonNode task, JsonNode order) {
    if (task == null || !JushuitanCreditPushPolicy.ordinary(order)
        || !Set.of("草稿", "审批中", "已批准").contains(order.path("status").asText())
        || !task.path("orderId").asText().equals(order.path("id").asText())
        || !JushuitanOrderIdentity.valid(task.path("soId").asText(), task.path("orderSnapshot"))
        || !JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(task.path("accountingMode").asText())
        || !JushuitanCreditPushPolicy.sameApprovedContents(task.path("orderSnapshot"), order)) return false;
    try { LegacyHistoryPolicy.requireShipmentReady(db, order); }
    catch (com.emie.crm.common.exception.ApiException unverified) { return false; }
    boolean submission = JushuitanCreditPushPolicy.isParallelJob(task);
    if (submission && !JushuitanCreditPushPolicy.optedIn(task.path("orderSnapshot"))) return false;
    if (!submission && task.path("policyVersion").asInt() != JushuitanCreditPushPolicy.VERSION) return false;
    var approval = loadApproval(order.path("id").asText(), true);
    return approval != null && approval.path("creditPushPolicyVersion").asInt() == task.path("policyVersion").asInt()
        && (!submission || task.hasNonNull("orderEditApprovalId") || JushuitanCreditPushPolicy.sameApprovedContents(approval.path("orderSnapshot"), order))
        && "APPROVED".equals(approval.path("status").asText()) && !approval.path("uuid").asText().isBlank()
        && !approval.path("instanceCode").asText().isBlank()
        && "已批准".equals(order.path("status").asText())
        && JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(approval.path("creditPushAccountingMode").asText())
        && approval.path("uuid").asText().equals(task.path("approvalUuid").asText())
        && approval.path("instanceCode").asText().equals(task.path("instanceCode").asText());
  }

  private ObjectNode linkedShipment(String orderId) {
    var rows = db.rows("SELECT payload FROM jst_shipments WHERE order_id=?", orderId);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  private static boolean needsReconciliation(JsonNode task, JsonNode shipment) {
    return Set.of("UNKNOWN", "SUBMITTING").contains(task.path("status").asText())
        || (task.path("attempted").asBoolean() || shipment != null && shipment.path("upstreamAttempted").asBoolean())
            && !definitelyRejected(task, shipment);
  }

  private static boolean definitelyRejected(JsonNode task, JsonNode shipment) {
    return shipment != null && task.path("orderId").asText().equals(shipment.path("orderId").asText())
        && task.path("soId").asText().equals(shipment.path("soId").asText())
        && task.path("environment").asText().equals(shipment.path("environment").asText())
        && "FAILED".equals(shipment.path("status").asText())
        && shipment.path("upstreamAttempted").asBoolean() && shipment.path("confirmedRejected").asBoolean();
  }

  private boolean reconcilable(JsonNode task, JsonNode order) {
    if (!task.path("orderId").asText().equals(order.path("id").asText())
        || !JushuitanCreditPushPolicy.ordinary(task.path("orderSnapshot"))
        || !JushuitanOrderIdentity.valid(task.path("soId").asText(), task.path("orderSnapshot"))
        || !JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(task.path("accountingMode").asText())) return false;
    if (JushuitanCreditPushPolicy.isParallelJob(task)) return JushuitanCreditPushPolicy.optedIn(task.path("orderSnapshot"))
        && !task.path("submissionId").asText().isBlank();
    var approval = loadApproval(task.path("orderId").asText(), true);
    return task.path("policyVersion").asInt() == JushuitanCreditPushPolicy.VERSION && approval != null
        && !task.path("approvalUuid").asText().isBlank() && !task.path("instanceCode").asText().isBlank()
        && task.path("approvalUuid").asText().equals(approval.path("uuid").asText())
        && task.path("instanceCode").asText().equals(approval.path("instanceCode").asText());
  }

  private boolean approvalStopped(JsonNode task) {
    var approval = loadApproval(task.path("orderId").asText(), true);
    return approval != null && Set.of("REJECTED", "CANCELED", "DELETED").contains(approval.path("status").asText());
  }

  private static void pause(ObjectNode task) {
    task.put("status", "PAUSED").put("message", "飞书审批已驳回或撤回，ERP新推送已停止；请修改并重新提交")
        .put("nextAttemptAt", Long.MAX_VALUE).put("updatedAt", CrmRepository.now());
    task.remove(List.of("attemptId", "leaseUntil"));
  }

  private void requireApproved(JsonNode approval, JsonNode order) {
    LegacyHistoryPolicy.requireShipmentReady(db, order);
    require(approval != null && "APPROVED".equals(approval.path("status").asText())
        && !approval.path("instanceCode").asText().isBlank() && !approval.path("uuid").asText().isBlank()
        && JushuitanCreditPushPolicy.ordinary(order) && "已批准".equals(order.path("status").asText()),
        "仅飞书已批准的普通销售订单可按账期推送");
  }

  private JsonNode order(JsonNode state, String orderId) {
    for (var row : state.path("orders")) if (orderId.equals(row.path("id").asText())) return row;
    return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
  }

  private ObjectNode load(String orderId, boolean lock) {
    var rows = db.rows(SELECT + (lock ? " FOR UPDATE" : ""), orderId);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  private ObjectNode loadApproval(String orderId, boolean lock) {
    var rows = db.rows(APPROVAL_SELECT + (lock ? " FOR UPDATE" : ""), orderId);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  private void store(ObjectNode task) {
    db.jdbc().update("UPDATE jst_credit_pushes SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?",
        db.encode(task), task.path("orderId").asText());
  }

  private void storeLegacy(ObjectNode approval) {
    var task = approval.path("creditPush");
    db.jdbc().update("INSERT INTO jst_credit_pushes(order_id,payload) VALUES(?,?) ON DUPLICATE KEY UPDATE payload=VALUES(payload),updated_at=CURRENT_TIMESTAMP(3)",
        approval.path("orderId").asText(), db.encode(task));
    db.jdbc().update("UPDATE feishu_order_approvals SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=? AND status='APPROVED' AND instance_code=?",
        db.encode(approval), approval.path("orderId").asText(), approval.path("instanceCode").asText());
  }

  private static String safe(String text) {
    return text == null ? "账期推送暂未完成，请核对原单" : text.replaceAll("[\\p{Cntrl}]", " ").substring(0, Math.min(400, text.length()));
  }

  private record Claim(Submission submission, boolean reconcile) {}
}
