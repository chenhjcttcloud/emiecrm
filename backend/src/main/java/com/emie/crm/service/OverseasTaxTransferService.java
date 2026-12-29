package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Domestic approval commits an immutable outbox; overseas operators submit their own approvals. */
@Service
public class OverseasTaxTransferService {
  private static final long LEASE_MS = 90_000;
  private static final String WORKFLOW = "DOMESTIC_APPROVAL_FIRST";
  private static final int MAX_REQUEST_BYTES = 29 * 1024 * 1024;
  private static final List<String> PUBLIC_FIELDS = List.of("orderId", "requestId", "status", "message", "targetOrderId",
      "targetStatus", "approvalStatus", "domesticApprovalStatus", "createdAt", "updatedAt", "attempts");
  private final CrmRepository db;
  private final BusinessService business;
  private final AssetService assets;
  private final TransactionTemplate tx;
  private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("crm-tax-sync").daemon(true).factory());
  private final AtomicBoolean workerRunning = new AtomicBoolean();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
      .followRedirects(HttpClient.Redirect.NEVER).build();
  @Value("${CRM_OVERSEAS_TAX_URL:}") private String overseasUrl = "";
  @Value("${CRM_TAX_SYNC_KEY:}") private String syncKey = "";
  @Value("${CRM_FEISHU_APP_ID:}") private String domesticAppId = "";
  @Value("${CRM_TAX_SYNC_HTTP_TIMEOUT_MS:20000}") private long httpTimeoutMillis = 20_000;

  public OverseasTaxTransferService(CrmRepository db, BusinessService business, AssetService assets,
      PlatformTransactionManager manager) {
    this.db = db; this.business = business; this.assets = assets; this.tx = new TransactionTemplate(manager);
  }

  public Map<String, Object> config(Actor actor) {
    actor.require("business.read");
    return Map.of("enabled", actor.canDeclareOverseasTax() && configured(), "afterDomesticApproval", true, "automaticOverseasApproval", false);
  }

  private boolean configured() {
    if (syncKey.length() < 32 || syncKey.chars().anyMatch(Character::isISOControl)) return false;
    try { endpoint(""); return true; } catch (RuntimeException failure) { return false; }
  }

  private URI endpoint(String suffix) {
    URI base = URI.create(overseasUrl.strip());
    require(base.getHost() != null && Set.of("https", "http").contains(base.getScheme())
        && base.getUserInfo() == null && base.getQuery() == null && base.getFragment() == null,
        "请配置海外 CRM 同步地址");
    String host = base.getHost();
    require("https".equals(base.getScheme()) || Set.of("localhost", "127.0.0.1", "host.docker.internal", "overseas-crm").contains(host),
        "海外同步地址须使用 HTTPS，本机容器联调除外");
    return URI.create(base.toString().replaceAll("/+$", "") + "/api/integrations/domestic-tax/orders" + suffix);
  }

  public List<ObjectNode> list(Actor actor) {
    actor.require("business.read");
    if (!actor.canDeclareOverseasTax()) return List.of();
    var allowed = actor.shopRestricted() ? TaxOrderAccess.visibleIds(db.state(false), actor) : java.util.Set.<String>of();
    // Never load queued attachment bodies merely to display the public status list.
    return db.rows("""
        SELECT JSON_EXTRACT(payload,'$.orderId') AS orderId,
          JSON_EXTRACT(payload,'$.requestId') AS requestId,
          JSON_EXTRACT(payload,'$.status') AS status,
          JSON_EXTRACT(payload,'$.message') AS message,
          JSON_EXTRACT(payload,'$.targetOrderId') AS targetOrderId,
          JSON_EXTRACT(payload,'$.targetStatus') AS targetStatus,
          JSON_EXTRACT(payload,'$.approvalStatus') AS approvalStatus,
          JSON_EXTRACT(payload,'$.domesticApprovalStatus') AS domesticApprovalStatus,
          JSON_EXTRACT(payload,'$.createdAt') AS createdAt,
          JSON_EXTRACT(payload,'$.updatedAt') AS updatedAt,
          JSON_EXTRACT(payload,'$.attempts') AS attempts
        FROM overseas_tax_transfers ORDER BY updated_at DESC
        """).stream().map(row -> {
          var result = db.object();
          // A missing JSON member is SQL NULL; an explicit JSON null remains "null".
          // Parsing each projected JSON value preserves the existing field types and omissions.
          for (String field : PUBLIC_FIELDS)
            if (row.get(field) != null) result.set(field, db.parse(row.get(field).toString()));
          return result;
        }).filter(record -> !actor.shopRestricted() || allowed.contains(record.path("orderId").asText())).toList();
  }

  /** Old clients may read a completed handoff, but cannot bypass domestic approval. */
  public ObjectNode submit(String orderId, JsonNode body, Actor actor) {
    actor.require("business.read"); actor.require("business.write");
    if (!actor.canDeclareOverseasTax() && TaxOrderAccess.hiddenIds(db.state(false), actor).contains(orderId))
      throw new ApiException(404, "订单不存在");
    TaxOrderAccess.requireDeclaration(actor);
    return tx.execute(transaction -> {
      var state = db.state(true);
      if (actor.shopRestricted()) TaxOrderAccess.requireVisible(findOrder(state, orderId), actor);
      var prior = load(orderId, true);
      if (prior != null && actor.name().equals(prior.path("actor").asText())
          && body.path("requestId").asText().equals(prior.path("requestId").asText())) {
        var incoming = findOrder(body.path("data"), orderId);
        require(incoming.equals(prior.path("proposalSnapshot")) || incoming.equals(prior.path("orderSnapshot")),
            "订单已转交海外，不能覆盖原同步内容");
        return TaxOrderAccess.visibleResult(response(state, prior), actor);
      }
      throw new ApiException(409, "海外退税订单已改为先走国内飞书审批，请刷新页面后从国内审批入口提交");
    });
  }

  boolean hasTransfer(String orderId) {
    return !db.rows("SELECT order_id FROM overseas_tax_transfers WHERE order_id=?", orderId).isEmpty();
  }

  private static boolean unpaid(JsonNode order) {
    try { return new BigDecimal(order.path("paid").asText("0")).signum() == 0; }
    catch (NumberFormatException invalid) { return false; }
  }

  /** Local validation only: missing overseas configuration must not block domestic approval. */
  void validateSubmission(JsonNode state, JsonNode order, String actor) {
    require(BusinessService.isTaxDeclaration(order) && "销售订单".equals(order.path("type").asText())
        && !order.hasNonNull("deletedAt") && unpaid(order),
        "仅未收款的海外退税销售订单可提交国内审批");
    require(db.encode(envelope(state, order, actor, "00000000-0000-0000-0000-000000000000"))
        .getBytes(StandardCharsets.UTF_8).length <= MAX_REQUEST_BYTES - 2048,
        "订单及附件超过跨系统同步容量，请减少附件后重新提交国内审批");
  }

  /** Called inside the native APPROVED transaction, after its verified instance is persisted. */
  void enqueueApproved(JsonNode state, ObjectNode order, ObjectNode approval) {
    String orderId = order.path("id").asText();
    require(BusinessService.isTaxDeclaration(order) && "销售订单".equals(order.path("type").asText())
        && "已批准".equals(order.path("status").asText()) && !order.hasNonNull("deletedAt")
        && unpaid(order)
        && "APPROVED".equals(approval.path("status").asText())
        && orderId.equals(approval.path("orderId").asText()), "海外同步须由国内销售审批通过后触发");
    var original = approval.path("orderSnapshot");
    require(original.isObject() && BusinessService.isTaxDeclaration(original), "国内审批缺少原海外退税订单快照");
    ObjectNode expected = original.deepCopy(); ObjectNode actual = order.deepCopy();
    expected.remove(List.of("status", "updated")); actual.remove(List.of("status", "updated"));
    require(expected.equals(actual), "国内审批内容与海外退税订单不一致，不能转交海外");
    String requestId = approval.path("uuid").asText();
    require(requestId.matches("[A-Za-z0-9_-]{8,64}"), "国内审批申请编号无效，无法创建海外同步记录");
    var prior = load(orderId, true);
    if (prior != null) {
      require(!WORKFLOW.equals(prior.path("workflow").asText()) || requestId.equals(prior.path("requestId").asText()),
          "该订单已有不同审批的海外同步记录，请核对原订单");
      return;
    }
    String actor = approval.path("submittedBy").asText();
    if (actor.isBlank()) {
      var identities = db.rows("SELECT user_name FROM feishu_identities WHERE app_id=? AND open_id=?", domesticAppId,
          approval.path("openId").asText());
      if (identities.size() == 1) actor = identities.getFirst().get("user_name").toString();
    }
    var envelope = envelope(state, order, actor, requestId);
    var proof = envelope.putObject("domesticApproval").put("status", "APPROVED").put("uuid", requestId);
    for (String key : List.of("instanceCode", "updatedAt")) if (approval.has(key)) proof.set(key, approval.path(key));
    require(db.encode(envelope).getBytes(StandardCharsets.UTF_8).length <= MAX_REQUEST_BYTES,
        "已批准订单超过跨系统同步容量，请联系管理员核对附件");
    String now = CrmRepository.now();
    var transfer = db.object().put("orderId", orderId).put("requestId", requestId).put("actor", actor)
        .put("workflow", WORKFLOW).put("status", "QUEUED").put("attempts", 0)
        .put("createdAt", now).put("updatedAt", now)
        .put("message", "国内审批已通过，待同步海外 CRM，无需再次发起海外订单审批");
    transfer.set("orderSnapshot", order.deepCopy()); transfer.set("envelope", envelope);
    db.jdbc().update("INSERT INTO overseas_tax_transfers(order_id,status,payload) VALUES(?,?,?)", orderId, "QUEUED", db.encode(transfer));
    db.audit(actor.isBlank() ? "国内飞书审批" : actor, "国内审批通过，登记海外退税订单同步：" + orderId);
  }

  private ObjectNode envelope(JsonNode state, JsonNode order, String actor, String requestId) {
    var result = db.object().put("version", 1).put("sourceSystem", "domestic")
        .put("sourceOrderId", order.path("id").asText()).put("requestId", requestId);
    result.set("order", order.deepCopy());
    JsonNode customer = null;
    for (var row : state.path("customers")) if (row.path("id").equals(order.path("customerId"))) customer = row;
    require(customer != null, "请确认海外退税订单客户资料");
    var customerCopy = db.object();
    for (String key : List.of("id", "name", "entity", "owner", "status", "channel", "links", "contact", "position", "phone", "wechat"))
      if (customer.has(key)) customerCopy.set(key, customer.path(key).deepCopy());
    result.set("customer", customerCopy);
    var productIds = new LinkedHashSet<String>();
    for (var line : order.path("items")) productIds.add(line.path("product").asText());
    var productCopies = result.putArray("products");
    for (var product : state.path("products")) if (productIds.remove(product.path("id").asText())) {
      var copy = db.object();
      for (String key : List.of("id", "name", "model", "code", "unit", "source", "enabled", "jstSku", "jstEnvironment", "price"))
        if (product.has(key)) copy.set(key, product.path(key).deepCopy());
      productCopies.add(copy);
    }
    require(productIds.isEmpty(), "海外退税订单商品资料不完整");
    var imageState = db.object(); imageState.putArray("products"); imageState.putArray("orders").add(order.deepCopy());
    result.set("assets", db.tree(assets.backup(imageState)));
    var sourceActor = result.putObject("sourceActor").put("userName", actor);
    var profiles = db.rows("SELECT display_name FROM user_profiles WHERE name=? AND status='启用'", actor);
    if (!profiles.isEmpty()) sourceActor.put("displayName", profiles.getFirst().get("display_name").toString());
    var identities = db.rows("SELECT feishu_user_id FROM feishu_identities WHERE app_id=? AND user_name=?", domesticAppId, actor);
    if (identities.size() == 1) sourceActor.put("feishuUserId", identities.getFirst().get("feishu_user_id").toString());
    return result;
  }

  public ObjectNode retry(String orderId, Actor actor) {
    actor.require("business.read"); actor.require("business.write");
    if (!actor.canDeclareOverseasTax()) throw new ApiException(404, "订单不存在");
    if (!configured()) throw new ApiException(503, "海外退税订单同步未配置，请联系管理员");
    return tx.execute(transaction -> {
      var state = db.state(true);
      if (actor.shopRestricted()) TaxOrderAccess.requireVisible(findOrder(state, orderId), actor);
      var transfer = load(orderId, true); require(transfer != null, "找不到海外退税订单同步记录");
      if (!WORKFLOW.equals(transfer.path("workflow").asText())) {
        if (!"SYNCED".equals(transfer.path("status").asText())) transfer.put("status", "REVIEW_REQUIRED");
        transfer.put("nextAttemptAt", 0).put("message", "旧版转交记录将只核对海外接收情况，不会重复送审；请联系管理员核对");
        db.jdbc().update("UPDATE overseas_tax_polls SET next_attempt_at=0 WHERE order_id=? AND claim_id IS NULL", orderId);
        store(transfer); return publicRecord(transfer);
      }
      require(domesticApproved(state, transfer), "国内审批尚未通过或原审批已变化，不能重试海外同步");
      if (!"SYNCED".equals(transfer.path("status").asText())
          && !("SENDING".equals(transfer.path("status").asText()) && transfer.path("leaseUntil").asLong() > System.currentTimeMillis())) {
        transfer.put("status", "QUEUED").put("nextAttemptAt", 0).put("message", "已安排重试原海外退税订单");
        store(transfer); db.audit(actor.name(), "重试海外退税订单同步：" + orderId);
      }
      return publicRecord(transfer);
    });
  }

  private record Work(String orderId, String claimId, JsonNode envelope) {
    boolean poll() { return envelope == null; }
  }

  private boolean domesticApproved(JsonNode state, JsonNode transfer) {
    JsonNode order;
    try { order = findOrder(state, transfer.path("orderId").asText()); }
    catch (ApiException missing) { return false; }
    if (!BusinessService.isTaxDeclaration(order) || !"已批准".equals(order.path("status").asText())
        || !order.equals(transfer.path("orderSnapshot"))) return false;
    var records = db.rows("SELECT payload FROM feishu_order_approvals WHERE order_id=?", transfer.path("orderId").asText());
    if (records.size() != 1) return false;
    var approval = db.parse(records.getFirst().get("payload").toString());
    return "APPROVED".equals(approval.path("status").asText())
        && transfer.path("requestId").asText().equals(approval.path("uuid").asText());
  }

  // The transfer row is already locked. While claimed, next_attempt_at is the lease expiry.
  // The first GET honors the previous version's schedule without rewriting the attachment snapshot.
  private Work claimPoll(String orderId, long now, long firstDue) {
    var rows = db.rows("SELECT next_attempt_at FROM overseas_tax_polls WHERE order_id=? FOR UPDATE", orderId);
    long due = rows.isEmpty() ? firstDue : ((Number) rows.getFirst().get("next_attempt_at")).longValue();
    if (due > now) return null;
    String token = UUID.randomUUID().toString();
    db.jdbc().update("""
        INSERT INTO overseas_tax_polls(order_id,claim_id,next_attempt_at) VALUES(?,?,?) AS incoming
        ON DUPLICATE KEY UPDATE claim_id=incoming.claim_id,next_attempt_at=incoming.next_attempt_at
        """, orderId, token, now + LEASE_MS);
    return new Work(orderId, token, null);
  }

  private Work claim(String orderId, boolean synced) {
    return tx.execute(transaction -> {
      if (synced) {
        var rows = db.rows("""
            SELECT GREATEST(COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.nextAttemptAt')) AS SIGNED),0),
                            COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.leaseUntil')) AS SIGNED),0)) AS due
            FROM overseas_tax_transfers WHERE order_id=? AND status='SYNCED' FOR UPDATE
            """, orderId);
        if (rows.isEmpty()) return null;
        return claimPoll(orderId, System.currentTimeMillis(), ((Number) rows.getFirst().get("due")).longValue());
      }
      var state = db.state(true);
      var transfer = load(orderId, true);
      if (transfer == null) return null;
      long now = System.currentTimeMillis();
      if (transfer.path("leaseUntil").asLong() > now) return null;
      if ("SYNCED".equals(transfer.path("status").asText()) || !WORKFLOW.equals(transfer.path("workflow").asText()))
        return claimPoll(orderId, now, transfer.path("nextAttemptAt").asLong());
      if (transfer.path("nextAttemptAt").asLong() > now) return null;
      if (!domesticApproved(state, transfer)) {
        transfer.put("status", "BLOCKED").put("message", "国内原审批或订单状态已变化，已暂停海外同步，请联系管理员核对")
            .put("nextAttemptAt", now + 60_000);
        store(transfer); return null;
      }
      String claimId = UUID.randomUUID().toString();
      transfer.put("claimId", claimId).put("leaseUntil", now + LEASE_MS);
      transfer.put("status", "SENDING").put("attempts", transfer.path("attempts").asInt() + 1);
      store(transfer);
      return new Work(orderId, claimId, transfer.path("envelope"));
    });
  }

  @Scheduled(fixedDelayString="${CRM_TAX_SYNC_INTERVAL_MS:15000}", initialDelayString="${CRM_TAX_SYNC_INITIAL_DELAY_MS:45000}")
  public void scheduleDispatch() {
    if (!configured() || !workerRunning.compareAndSet(false, true)) return;
    try { worker.execute(() -> { try { dispatch(); } finally { workerRunning.set(false); } }); }
    catch (RejectedExecutionException stopped) { workerRunning.set(false); }
  }

  @PreDestroy public void close() { worker.shutdownNow(); }

  // HTTP waits run on a dedicated worker, away from the existing Feishu and ERP schedulers.
  public void dispatch() {
    if (!configured()) return;
    for (var row : db.rows("""
        SELECT t.order_id,t.status,COALESCE(p.next_attempt_at,
          GREATEST(COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(t.payload,'$.nextAttemptAt')) AS SIGNED),0),
                   COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(t.payload,'$.leaseUntil')) AS SIGNED),0))) AS due
        FROM overseas_tax_transfers t LEFT JOIN overseas_tax_polls p ON p.order_id=t.order_id
        HAVING due<=? ORDER BY due,t.updated_at,t.order_id LIMIT 20
        """, System.currentTimeMillis())) {
      Work work = claim(row.get("order_id").toString(), "SYNCED".equals(row.get("status")));
      if (work != null) deliver(work);
    }
  }

  private void deliver(Work work) {
    try {
      String suffix = work.poll() ? "/" + URLEncoder.encode(work.orderId(), StandardCharsets.UTF_8).replace("+", "%20") : "";
      long timeout = Math.max(100, Math.min(60_000, httpTimeoutMillis));
      var builder = HttpRequest.newBuilder(endpoint(suffix)).timeout(Duration.ofMillis(timeout))
          .header("X-CRM-Sync-Key", syncKey).header("Accept", "application/json");
      HttpRequest request = work.poll() ? builder.GET().build() : builder.header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(db.encode(work.envelope()), StandardCharsets.UTF_8)).build();
      var pending = http.sendAsync(request, ignored -> new LimitedResponseBody());
      HttpResponse<byte[]> response;
      try { response = pending.get(timeout, TimeUnit.MILLISECONDS); }
      catch (TimeoutException failure) { pending.cancel(true); throw new IOException("Overseas response timeout"); }
      catch (ExecutionException failure) { throw new IOException("Overseas response failed", failure.getCause()); }
      catch (InterruptedException failure) { pending.cancel(true); throw failure; }
      JsonNode value = db.parse(new String(response.body(), StandardCharsets.UTF_8));
      if (response.statusCode() / 100 != 2) {
        String message = value.path("error").asText(value.path("message").asText("海外 CRM 暂未接收海外退税订单"));
        throw new ApiException(response.statusCode(), message.length() > 300 ? message.substring(0, 300) : message);
      }
      require(value.path("received").asBoolean() && work.orderId().equals(value.path("sourceOrderId").asText())
          && !value.path("orderId").asText().isBlank(), "海外返回的订单关联无效，请核对原同步记录");
      finish(work, value, null);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt(); finish(work, null, "海外同步连接已中断，将重试原订单");
    } catch (ApiException failure) {
      finish(work, null, failure.getMessage());
    } catch (IOException | RuntimeException failure) {
      finish(work, null, "暂时无法确认海外接收结果，将使用原订单重试");
    }
  }

  /** Limits both memory and, with the future deadline above, the time spent receiving a response. */
  private static final class LimitedResponseBody implements HttpResponse.BodySubscriber<byte[]> {
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private Flow.Subscription subscription;
    public CompletionStage<byte[]> getBody() { return result; }
    public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(Long.MAX_VALUE); }
    public void onNext(List<ByteBuffer> buffers) {
      for (var buffer : buffers) {
        if ((long) bytes.size() + buffer.remaining() > 1024 * 1024) {
          subscription.cancel(); result.completeExceptionally(new IOException("Overseas response too large")); return;
        }
        byte[] part = new byte[buffer.remaining()]; buffer.get(part); bytes.writeBytes(part);
      }
    }
    public void onError(Throwable failure) { result.completeExceptionally(failure); }
    public void onComplete() { result.complete(bytes.toByteArray()); }
  }

  private void finish(Work work, JsonNode response, String error) {
    tx.executeWithoutResult(transaction -> {
      var current = load(work.orderId(), true);
      if (current == null) return;
      long next = System.currentTimeMillis() + (error != null && !work.poll() ? 30_000 : 60_000);
      if (work.poll()) {
        int released = db.jdbc().update("""
            UPDATE overseas_tax_polls SET claim_id=NULL,next_attempt_at=? WHERE order_id=? AND claim_id=?
            """, next, work.orderId(), work.claimId());
        if (released != 1) return; // A later worker reclaimed the expired lease.
      } else if (!work.claimId().equals(current.path("claimId").asText())) return;
      var previous = publicRecord(current);
      current.remove(List.of("leaseUntil", "claimId"));
      if (error == null) {
        String priorTarget = current.path("targetOrderId").asText();
        if (!priorTarget.isBlank() && !priorTarget.equals(response.path("orderId").asText()))
          throw new ApiException("海外来源单关联发生冲突，请联系管理员核对");
        current.put("status", "SYNCED").put("targetOrderId", response.path("orderId").asText())
            .put("targetStatus", response.path("status").asText()).put("approvalStatus", response.path("approvalStatus").asText())
            .put("message", response.path("message").asText("已同步海外 CRM，沿用国内审批结果，无需海外再次订单审批"));
        if (response.has("domesticApprovalStatus"))
          current.put("domesticApprovalStatus", response.path("domesticApprovalStatus").asText());
      } else {
        if (!work.poll()) current.put("status", "FAILED");
        else if (!"SYNCED".equals(current.path("status").asText())) current.put("status", "REVIEW_REQUIRED");
        current.put("message", error);
      }
      if (work.poll() && previous.equals(publicRecord(current))) return;
      current.put("nextAttemptAt", next);
      store(current);
    });
  }

  private ObjectNode load(String orderId, boolean lock) {
    var rows = db.rows("SELECT payload FROM overseas_tax_transfers WHERE order_id=?" + (lock ? " FOR UPDATE" : ""), orderId);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  private void store(ObjectNode transfer) {
    transfer.put("updatedAt", CrmRepository.now());
    db.jdbc().update("UPDATE overseas_tax_transfers SET status=?,payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?",
        transfer.path("status").asText(), db.encode(transfer), transfer.path("orderId").asText());
  }

  private ObjectNode response(JsonNode state, JsonNode transfer) {
    var result = db.object(); result.set("state", state); result.set("transfer", publicRecord(transfer)); return result;
  }

  private ObjectNode publicRecord(JsonNode transfer) {
    var result = db.object();
    for (String key : PUBLIC_FIELDS)
      if (transfer.has(key)) result.set(key, transfer.path(key));
    return result;
  }

  private JsonNode findOrder(JsonNode state, String id) {
    for (var order : state.path("orders")) if (id.equals(order.path("id").asText())) return order;
    throw new ApiException("找不到要转交海外的订单");
  }
}
