package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Two-phase credit submissions. Each write is reserved before I/O; recovery is read-only. */
@Service
final class JushuitanPreapproval {
  private final CrmRepository db;
  private final TransactionTemplate tx;
  private final ObjectMapper mapper;
  private final JushuitanClient client;
  private final JushuitanService erp;
  private final String environment;
  private final boolean enabled;
  private static final Set<String> STOP = Set.of("REJECTED","CANCELED","DELETED");

  JushuitanPreapproval(CrmRepository db, PlatformTransactionManager manager, ObjectMapper mapper,
      JushuitanClient client, JushuitanService erp, @Value("${CRM_JST_ENV:sandbox}") String environment,
      @Value("${CRM_JST_PREAPPROVAL:false}") boolean enabled, @Value("${CRM_JST_CREDIT_ACCOUNTING_MODE:}") String mode) {
    this.db=db; this.tx=new TransactionTemplate(manager); this.mapper=mapper; this.client=client;
    this.erp=erp; this.environment=environment;
    this.enabled=enabled && JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(mode)
        && Set.of("sandbox","production").contains(environment);
  }

  @Scheduled(initialDelay=36000, fixedDelayString="${CRM_JST_CREDIT_PUSH_POLL_MS:15000}")
  void poll() {
    for (var row : db.rows("""
        SELECT order_id FROM jst_credit_pushes
        WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.status'))='PRE_APPROVAL'
        AND COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.nextAttemptAt')) AS UNSIGNED),0)<=?
        ORDER BY updated_at,order_id LIMIT 10
        """,System.currentTimeMillis())) {
      String id=row.get("order_id").toString();
      try { process(id); }
      catch (RuntimeException error) {
        LoggerFactory.getLogger(getClass()).warn("Preapproval reconciliation pending {} ({})",id,error.getClass().getSimpleName());
      }
    }
  }

  private ObjectNode load(String sql, String id) {
    var rows=db.rows(sql,id);
    return rows.isEmpty()?null:(ObjectNode)db.parse(rows.getFirst().get("payload").toString());
  }

  private void save(ObjectNode task, String message, long delay) {
    task.put("message",message).put("updatedAt",CrmRepository.now()).put("nextAttemptAt",System.currentTimeMillis()+delay);
    db.jdbc().update("UPDATE jst_credit_pushes SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?",
        db.encode(task),task.path("orderId").asText());
  }

  private record Job(ObjectNode task, String decision) {}

  // All gateways to an external write re-read the same approval and order under the CRM state lock.
  private Job lock(String id, ObjectNode expected) {
    var state=db.state(true);
    var t=load("SELECT payload FROM jst_credit_pushes WHERE order_id=? FOR UPDATE",id);
    if (t==null || !"PRE_APPROVAL".equals(t.path("status").asText()) ||
        (expected!=null && !expected.path("preLease").equals(t.path("preLease")))) return null;
    if (expected==null && t.path("nextAttemptAt").asLong()>System.currentTimeMillis()) return null;
    var a=load("SELECT payload FROM feishu_order_approvals WHERE order_id=? FOR UPDATE",id);
    JsonNode order=mapper.missingNode();
    for (var candidate:state.path("orders")) if (id.equals(candidate.path("id").asText())) order=candidate;
    if (a==null || !id.equals(t.path("orderId").asText()) || !id.equals(a.path("orderId").asText())
        || !environment.equals(t.path("environment").asText()) || !environment.equals(a.path("creditPushEnvironment").asText())
        || !JushuitanCreditPushPolicy.isParallelJob(t) || a.path("creditPushPolicyVersion").asInt()!=2
        || !JushuitanCreditPushPolicy.ACCOUNTING_MODE.equals(a.path("creditPushAccountingMode").asText())
        || !JushuitanCreditPushPolicy.optedIn(t.path("orderSnapshot"))
        || !JushuitanOrderIdentity.valid(t.path("soId").asText(),t.path("orderSnapshot"))
        || t.path("approvalUuid").asText().isBlank() || !t.path("approvalUuid").equals(a.path("uuid"))
        || (!t.path("instanceCode").asText().isBlank() && !t.path("instanceCode").equals(a.path("instanceCode")))
        || !JushuitanCreditPushPolicy.sameApprovedContents(t.path("orderSnapshot"),order)
        || !JushuitanCreditPushPolicy.sameApprovedContents(a.path("orderSnapshot"),order)
        || !db.rows("SELECT order_id FROM jst_shipments WHERE order_id=?",id).isEmpty()
        || !db.rows("SELECT order_id FROM jst_document_sales WHERE order_id=?",id).isEmpty()) {
      save(t,"审批、订单或聚水潭关联变化，预推暂停，请人工核对",60000); return null;
    }
    String decision=a.path("status").asText();
    if (!t.path("attempted").asBoolean() && (!enabled || STOP.contains(decision) || "APPROVED".equals(decision)
        || "FAILED".equals(decision))) {
      t.remove("preStage");
      t.put("status","WAITING_APPROVAL");
      save(t,"未预推，按审批通过后推送流程处理",0); return null;
    }
    if ((!STOP.contains(decision) && (order.hasNonNull("deletedAt") || !JushuitanCreditPushPolicy.optedIn(order)))
        || a.path("instanceCode").asText().isBlank() || !(STOP.contains(decision)
        || ("PENDING".equals(decision) && "审批中".equals(order.path("status").asText()) && !a.hasNonNull("cancelRequestedBy"))
        || ("APPROVED".equals(decision) && "已批准".equals(order.path("status").asText())))) {
      save(t,"等待飞书审批状态确认",15000); return null;
    }
    LegacyHistoryPolicy.requireShipmentReady(db,order);
    t.put("instanceCode",a.path("instanceCode").asText());
    return new Job(t,decision);
  }

  void process(String id) {
    Job job=tx.execute(s->{
      var j=lock(id,null);
      if (j!=null) {
        j.task.put("preLease",UUID.randomUUID().toString());
        save(j.task,"正在核对聚水潭预推进度",120000);
      }
      return j;
    });
    if (job==null) return;
    var t=job.task;
    try {
      if ("NEW".equals(t.path("preStage").asText())) {
        // A shop leaving the rollout must not turn an already sent hold into an ordinary upload.
        var shop = t.at("/input/shopId");
        if (!enabled || !shop.isIntegralNumber() || !shop.canConvertToLong()
            || !client.preapprovalEnabledForShop(shop.longValue())) {
          tx.executeWithoutResult(s->{
            var current=lock(id,t);
            if (current==null) return;
            current.task.remove("preStage"); current.task.put("status","WAITING_APPROVAL");
            save(current.task,"当前店铺未开放预推，等待审批通过后推送",0);
          });
          return;
        }
        ObjectNode check=t.deepCopy();
        JushuitanCreditPushPolicy.validateIntent(check);
        require("QUEUED".equals(check.path("status").asText()),"预推资料不完整");
        var request=JushuitanOrderMapper.buildSubmittedCredit(mapper,t.path("orderSnapshot"),t.path("products"),
            t.path("input"),t.path("soId").asText(),"sandbox".equals(environment));
        erp.validateCreditRequest(request);
        JushuitanOrderIdentity.requireUnused(client,mapper,request);
        var origin=OrderRevisionService.executionOrigin(db,id,t.path("soId").asText());
        if (origin!=null) erp.verifyCancelledCreditRevision(origin);
        var canonical=db.parse(db.encode(request));
        require(request.equals((left,right)->left.isNumber() && right.isNumber()
            ?left.decimalValue().compareTo(right.decimalValue()):left.equals(right)?0:1,canonical),"预推金额精度异常");
        t.set("preRequest",canonical);
        if (!reserve(job,"HOLD_SENT")) return;
        receipt(t,client.stagedUpload("hold",hold(t),0));
        return;
      }
      if (!t.hasNonNull("oId") && "HOLD_SENT".equals(t.path("preStage").asText())) {
        require(enabled && client.preapprovalEnabled(),"网关预推未开启");
        receipt(t,client.stagedUpload("lookup",hold(t),0));
        return;
      }
      reconcile(job);
    } catch (RuntimeException error) {
      LoggerFactory.getLogger(getClass()).warn("Preapproval {} stage {} requires reconciliation ({})",
          id,t.path("preStage").asText(),error.getClass().getSimpleName());
      update(t,"预推结果待核对，请检查聚水潭原单、出库及审批状态，未确认的写入不会重发",60000);
    }
  }

  private void receipt(ObjectNode t,JsonNode reply) {
    var rows=reply.at("/data/datas");
    if (!rows.isArray()) rows=reply.path("datas");
    var ack=rows.path(0);
    require(reply.path("code").asInt(-1)==0 && rows.size()==1 && ack.path("so_id").equals(t.path("soId"))
        && ack.path("issuccess").isBoolean() && ack.path("issuccess").asBoolean()
        && ack.path("o_id").isIntegralNumber() && ack.path("o_id").canConvertToLong() && ack.path("o_id").asLong()>0,
        "预推回执不明确");
    t.put("oId",ack.path("o_id").asLong());
    update(t,"待付款单已接收，等待回查",0);
  }

  private ObjectNode hold(ObjectNode t) {
    ObjectNode request=t.path("preRequest").deepCopy();
    request.remove("pay");
    return request.put("shop_status","WAIT_BUYER_PAY");
  }

  private boolean reserve(Job job,String next) {
    var t=job.task;
    return Boolean.TRUE.equals(tx.execute(s->{
      var current=lock(t.path("orderId").asText(),t);
      if (current==null || !current.decision.equals(job.decision)
          || !current.task.path("preStage").equals(t.path("preStage"))) return false;
      t.put("preStage",next).put("attempted",true).put("attempts",t.path("attempts").asInt()+1);
      save(t,"聚水潭请求已登记，等待回查",120000);
      db.audit("SYSTEM","聚水潭审批预推 "+next+" "+t.path("orderId").asText(),
          db.object().put("soId",t.path("soId").asText()).put("instanceCode",t.path("instanceCode").asText()));
      return true;
    }));
  }

  private void update(ObjectNode t,String message,long delay) {
    tx.executeWithoutResult(s->{
      var current=lock(t.path("orderId").asText(),t);
      if (current!=null && current.task.path("preStage").equals(t.path("preStage"))) save(t,message,delay);
    });
  }

  private void reconcile(Job job) {
    var t=job.task;
    long oid=t.path("oId").asLong();
    var request=t.path("preRequest");
    var filter=db.object().put("shop_id",request.path("shop_id").asLong());
    filter.putArray("so_ids").add(t.path("soId").asText());
    var rows=erp.pages("/open/orders/single/query",filter.deepCopy(),"orders");
    var row=rows.path(0);
    require(oid>0 && rows.size()==1 && row.path("o_id").asLong()==oid && row.path("so_id").equals(t.path("soId"))
        && row.path("shop_id").asLong()==filter.path("shop_id").asLong(),"原单身份不明确");
    String status=row.path("status").asText();
    if ("Cancelled".equals(status)) {
      erp.verifyCancelledCreditRevision(shipment(t,false));
      complete(job,status,false); return;
    }
    require(row.path("pay_amount").isNumber() && row.path("paid_amount").isNumber()
        && row.path("pay_amount").decimalValue().compareTo(request.path("pay_amount").decimalValue())==0,"原单金额异常");
    var frozen=JushuitanOrderDifference.canonical(mapper,request,request,false);
    require(frozen.equals(JushuitanOrderDifference.canonical(mapper,row,frozen,true)),
        "聚水潭商品、金额、仓库或收件资料变化");
    if ("RELEASE_SENT".equals(t.path("preStage").asText()) && "APPROVED".equals(job.decision)
        && "WAIT_SELLER_SEND_GOODS".equals(row.path("shop_status").asText())
        && Set.of("WaitConfirm","WaitFConfirm","Question").contains(status)
        && row.path("paid_amount").decimalValue().compareTo(request.path("pay_amount").decimalValue())==0) {
      complete(job,status,true); return;
    }
    require("HOLD_SENT".equals(t.path("preStage").asText()) && "WaitPay".equals(status)
        && "WAIT_BUYER_PAY".equals(row.path("shop_status").asText()) && row.path("paid_amount").decimalValue().signum()==0,
        "订单不在预期待付款状态");
    if ("PENDING".equals(job.decision)) {
      update(t,"聚水潭已确认待付款，等待飞书审批结果",15000); return;
    }
    require(enabled && client.preapprovalEnabled(),"预推开关关闭");
    for (boolean archive:List.of(false,true))
      require(erp.pages("/open/orders/out/simple/query",filter.deepCopy().put("archive",archive),"datas").isEmpty(),"已有出库");
    if ("APPROVED".equals(job.decision)) {
      ObjectNode validated=request.deepCopy();
      erp.validateCreditRequest(validated);
      require(validated.equals(request),"商品信息变化，请人工核对");
      if (reserve(job,"RELEASE_SENT")) client.stagedUpload("release",request,oid);
    } else if (STOP.contains(job.decision) && reserve(job,"CANCEL_SENT")) {
      var biz=db.object().put("cancel_type","不需要了").put("remark","飞书审批未通过 "+job.decision);
      biz.putArray("o_ids").add(oid);
      client.mutate(t.path("submissionId").asText(),"/open/jushuitan/orderbyoid/cancel",biz);
    }
    update(t,"已提交聚水潭变更，等待原单回查",0);
  }

  private ObjectNode shipment(ObjectNode t,boolean released) {
    var record=db.object().put("creditFulfillment",true).put("upstreamAttempted",true).put("busy",false)
        .put("operator","飞书审批预推").put("updatedAt",CrmRepository.now());
    for (String key:List.of("orderId","soId","oId","environment","approvalUuid","instanceCode","policyVersion",
        "trigger","submissionId","createdAt","accountingMode")) record.set(key,t.path(key));
    record.set("snapshot",t.path("orderSnapshot"));
    record.set("request",released?t.path("preRequest"):hold(t));
    return record;
  }

  private void complete(Job job,String nativeStatus,boolean released) {
    var t=job.task;
    String id=t.path("orderId").asText();
    tx.executeWithoutResult(s->{
      var current=lock(id,t);
      if (current==null || (released && !"APPROVED".equals(current.decision))) return;
      String status=released?("Question".equals(nativeStatus)?"EXCEPTION":"ACCEPTED"):"CANCELLED";
      String message=released?"聚水潭已确认账期挂账，CRM实收不变":"聚水潭原单已确认取消";
      var record=shipment(t,released).put("nativeStatus",nativeStatus).put("status",status).put("message",message);
      record.putArray("events").addObject().put("time",CrmRepository.now()).put("message",message);
      db.jdbc().update("INSERT INTO jst_shipments(order_id,payload) VALUES(?,?)",id,db.encode(record));
      t.remove(List.of("preLease","preRequest","preStage"));
      t.put("status",status);
      save(t,message,0);
    });
  }
}
