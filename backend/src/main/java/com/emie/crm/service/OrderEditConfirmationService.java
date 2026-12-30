package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;
import static com.emie.crm.service.OrderEditorService.project;
import static com.emie.crm.service.OrderEditorService.token;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** A draft grants no ERP authority. Dispatch requires a version-bound confirmation by the creator or an administrator. */
@Service
public class OrderEditConfirmationService {
  private static final List<String> TERMS = List.of("items","freight","freeAmount","total","paid");
  private static final List<String> INPUT = List.of("requestId","baseOrderEtag","items","freight","reason","confirmed");
  private static final String CONFLICT = "订单、代拟内容或聚水潭进度已变化，请重新打开并核对";
  private final CrmRepository db;
  private final OrderEditorService editor;
  private final FeishuOrderNotesApprovalService unsent;
  private final JushuitanService jst;
  private final ObjectMapper mapper;
  private final TransactionTemplate tx;
  private final TransactionTemplate preview;
  private final String environment;

  public OrderEditConfirmationService(CrmRepository db, OrderEditorService editor, FeishuOrderNotesApprovalService unsent,
      JushuitanService jst, ObjectMapper mapper, PlatformTransactionManager manager, @Value("${CRM_JST_ENV:sandbox}") String env) {
    this.db=db; this.editor=editor; this.unsent=unsent; this.jst=jst; this.mapper=mapper;
    tx=new TransactionTemplate(manager); environment=env;
    preview=new TransactionTemplate(manager);
    preview.setReadOnly(true);
    preview.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  private record Context(JsonNode state, JsonNode order, JsonNode original, ObjectNode shipment, JsonNode before,
                         ObjectNode view, OrderSubmitter creator) {}
  private record Preview(Context context, ObjectNode previousResult) {}

  private OrderSubmitter access(String id, Actor actor, JsonNode state) {
    actor.require("business.read"); actor.require("business.write");
    editor.requiredOrder(state,id,actor);
    return OrderSubmitter.requireOperator(db,id,actor);
  }

  public ObjectNode get(String id, Actor actor) {
    var state=db.state(false);
    var creator=access(id,actor,state);
    try { return context(id,actor,state,false).view(); }
    catch (ApiException blocked) {
      if (blocked.status()!=400) throw blocked;
      return db.object().put("canSubmit",false).put("canConfirm",false).put("submitterName",creator.label())
          .put("environment",environment).put("blockedReason",blocked.getMessage());
    }
  }

  private Context context(String id, Actor actor, JsonNode state, boolean lock) {
    var creator=access(id,actor,state);
    var order=editor.requiredOrder(state,id,actor);
    var shipment=jst.externalApprovalRecord(id,lock);
    JushuitanOrderAccess.requireShipment(shipment,actor);
    var baseline=editor.changeContext(order,lock,shipment==null);
    var original=baseline.original();
    if (original.path("orderSnapshot").isObject()) TaxOrderAccess.requireVisible(original.path("orderSnapshot"),actor);
    FeishuOrderNotesApprovalService.requireNoPending(db,id,lock);
    boolean credit=JushuitanCreditPushPolicy.optedIn(order);
    var before=shipment==null ? order : ShipmentChangeProposal.currentOrder(state,shipment);
    boolean cancelled=shipment!=null && "CANCELLED".equals(shipment.path("status").asText());
    var view=db.object().put("canSubmit",true).put("canConfirm",true).put("submitterName",creator.label())
        .put("mode",shipment==null?"UNSENT":credit?"CREDIT":"AMEND").put("cancelled",cancelled)
        .put("willPush",shipment!=null || credit).put("environment",environment).put("baseOrderEtag",baseline.etag());
    view.set("currentOrder",project(before,TERMS));
    String references=editor.referenceVersion(state);
    view.put("referencesEtag",references);
    var version=db.object().put("etag",baseline.etag()).put("creator",creator.account()).put("environment",environment)
        .put("references",references);
    if (shipment!=null) {
      require(!original.path("uuid").asText().isBlank() && id.equals(shipment.path("orderId").asText()), "原审批或发货绑定不完整");
      view.put("soId",shipment.path("soId").asText()).put("warehouseId",shipment.at("/request/wms_co_id").asLong());
      var prior=shipment.path("externalApproval");
      require(!prior.isObject() || Set.of("REJECTED","CANCELED","DELETED","FAILED").contains(prior.path("status").asText())
          || ("APPROVED".equals(prior.path("status").asText())
             && Set.of("APPLIED","STALE","REVIEWED").contains(prior.path("applicationStatus").asText())),
          "请先核对尚未完成的变更");
      require(!JushuitanConfirmation.confirmed(shipment) || credit,"全款单已按聚水潭差异更新应收，请先核对收款与发货");
      ShipmentChangeProposal.verifyShipment(mapper,state,shipment,environment,"ORDER_EDIT",cancelled);
      require(cancelled || Set.of("WaitConfirm","WaitFConfirm","Question").contains(shipment.at("/lastExternalObservation/orders/0/status").asText()),
          "请先核对原单的付款和仓库状态");
      require(new BigDecimal(before.path("freeAmount").asText("0")).signum()==0,"含额外优惠的订单请先核对商品及应收");
      version.put("editVersion",shipment.path("editVersion").asText());
      version.set("prior",project(prior,List.of("id","status","applicationStatus")));
      if (CreditOrderEdit.requested(prior) && "APPROVED".equals(prior.path("status").asText())
          && "STALE".equals(prior.path("applicationStatus").asText()) && prior.path("formVerified").asBoolean()
          && original.path("uuid").equals(prior.at("/originalApprovalSnapshot/uuid"))
          && ApprovedCreditExecution.executionHash(before).equals(ApprovedCreditExecution.executionHash(prior.path("beforeOrder")))) {
        view.set("proposedOrder",project(prior.path("effectiveOrder"),TERMS));
        view.put("reason",prior.path("reason").asText()).put("requestedBy",prior.path("requestedBy").asText());
      }
    }
    var rows=db.rows("SELECT id,payload FROM order_edit_confirmations WHERE order_id=? AND status='DRAFT'"
        +(lock?" FOR UPDATE":""),id);
    require(rows.size()<=1,"存在多条待确认修改，请核对");
    if (!rows.isEmpty()) {
      var draft=db.parse(rows.getFirst().get("payload").toString());
      version.put("draft",rows.getFirst().get("id").toString());
      if (baseline.etag().equals(draft.path("etag").asText())) {
        view.put("proposalId",version.path("draft").asText()).put("requestedBy",draft.path("operator").asText())
            .put("reason",draft.path("reason").asText());
        view.set("proposedOrder",draft.path("proposedOrder"));
      }
    }
    view.put("version",token(version));
    return new Context(state,order,original,shipment,before,view,creator);
  }

  private ObjectNode candidate(Context ctx, JsonNode body) {
    var view=ctx.view();
    if (!view.path("version").equals(body.path("version")) || !view.path("baseOrderEtag").equals(body.path("baseOrderEtag"))
        || !view.path("proposalId").asText("").equals(body.path("proposalId").asText("")))
      throw new ApiException(409,CONFLICT);
    var before=ctx.before();
    boolean full="AMEND".equals(view.path("mode").asText());
    if (full) {
      require(BusinessService.freight(before).compareTo(BusinessService.freight(body))==0,"全款换单须保留原运费");
      // The full-payment amendment records a separate settlement before dispatch, including a refund.
      before=before.<ObjectNode>deepCopy().put("paid",0);
    }
    var effective=ApprovedOrderEdit.propose(mapper,before,ctx.state().path("products"),body,environment);
    effective.set("paid",ctx.before().path("paid"));
    require(!CreditOrderEdit.termsMatch(ctx.before(),effective),"合并相同商品与单价后订单没有变化");
    return effective;
  }

  private ObjectNode replay(String id, Actor actor, JsonNode input, String hash) {
    var rows=db.rows("SELECT order_id,fingerprint,payload FROM order_edit_confirmations WHERE actor_name=? AND request_id=?",
        actor.name(),input.path("requestId").asText());
    if (rows.isEmpty()) return null;
    var row=rows.getFirst();
    if (!id.equals(row.get("order_id")) || !hash.equals(row.get("fingerprint"))) throw new ApiException(409,"请求编号已用于其他修改");
    var saved=db.parse(row.get("payload").toString());
    return saved.has("amendmentId") ? progress(id,saved.path("amendmentId").asText())
        : project(saved.path("result"),List.of("status","message"));
  }

  public ObjectNode submit(String id, JsonNode input, Actor actor) {
    OrderEditorService.identity(id,input.path("requestId").asText());
    require(input.isObject() && input.path("confirmed").isBoolean() && input.path("confirmed").booleanValue(),
        "请核对修改前后明细，二次确认后提交");
    input.fieldNames().forEachRemaining(f -> require(INPUT.contains(f) || Set.of("intent","version","proposalId").contains(f),
        "只能修改商品、数量、单价和运费"));
    var reason=input.path("reason").asText().strip();
    require(input.path("reason").isTextual() && !reason.isBlank() && reason.length()<=200,"请填写修改原因（不超过200字）");
    var hash=token(input);
    // Read the request ledger, order and pending draft from one snapshot. A concurrent
    // confirmation can supersede the draft between queries. The write lock below rechecks both.
    var snapshot=preview.execute(t -> {
      var state=db.state(false);
      access(id,actor,state);
      JushuitanOrderAccess.requireShipment(jst.externalApprovalRecord(id,false),actor);
      var prior=replay(id,actor,input,hash);
      return prior==null ? new Preview(context(id,actor,state,false),null) : new Preview(null,prior);
    });
    if (snapshot.previousResult()!=null) return snapshot.previousResult();
    var initial=snapshot.context();
    // Older clients explicitly save a draft. A draft must never be upgraded to a confirmation.
    boolean draft="DRAFT".equals(input.path("intent").asText());
    if (draft && !FeishuChangeVerification.administrator(actor))
      throw new ApiException(403,"仅管理员可代拟修改");
    require(draft || "CONFIRM".equals(input.path("intent").asText()),"请明确确认修改或保存方案");
    var proposal=candidate(initial,input);
    var prepared=initial.shipment()!=null && !draft
        ? jst.prepareConfirmedEdit(initial.state(),initial.shipment(),initial.before(),proposal,initial.original(),actor,reason) : null;
    var result=tx.execute(t -> {
      var locked=db.state(true);
      access(id,actor,locked);
      var existing=replay(id,actor,input,hash);
      if (existing!=null) return existing;
      var ctx=context(id,actor,locked,true);
      var effective=candidate(ctx,input);
      require(FeishuChangeVerification.sameFields(effective,proposal)
          && FeishuChangeVerification.sameFields(JushuitanCreditPushPolicy.products(effective,locked.path("products")),
              JushuitanCreditPushPolicy.products(proposal,initial.state().path("products"))),CONFLICT);
      String confirmationId=UUID.randomUUID().toString();
      String authority=draft?"ADMIN_DRAFT":ctx.creator().authority(actor);
      var record=db.object().put("operator",actor.name()).put("reason",reason).put("etag",ctx.view().path("baseOrderEtag").asText())
          .put("operatorRole",actor.role()).put("confirmedAs",authority).put("submitterAccount",ctx.creator().account());
      record.set("proposedOrder",project(effective,TERMS));
      if (ctx.view().has("proposalId")) record.set("proposalId",ctx.view().path("proposalId"));
      var response=db.object();
      if (draft) {
        response.put("status","DRAFT").put("message","修改已保存，待原提交人或管理员核对确认，尚未推送");
      } else if (ctx.shipment()==null) {
        response.setAll(project(unsent.confirmEdit(id,project(input,INPUT),actor),List.of("status","message")));
      } else {
        require(prepared!=null,CONFLICT);
        record.set("amendmentId",prepared.path("id"));
        jst.saveConfirmedEdit(ctx.shipment(),prepared,confirmationId,actor);
        response.put("dispatch",true);
      }
      record.set("result",response.deepCopy());
      db.jdbc().update("UPDATE order_edit_confirmations SET status='SUPERSEDED' WHERE order_id=? AND status='DRAFT'",id);
      db.jdbc().update("INSERT INTO order_edit_confirmations(id,order_id,actor_name,request_id,fingerprint,status,payload) VALUES(?,?,?,?,?,?,?)",
          confirmationId,id,actor.name(),input.path("requestId").asText(),hash,draft?"DRAFT":"CONFIRMED",db.encode(record));
      if (ctx.shipment()!=null || draft) {
        var detail=OrderChangeAudit.identity(db,ctx.order(),actor.role()).put("type","ORDER_EXECUTION_CHANGE")
            .put("orderId",id).put("operationId",confirmationId).put("operator",actor.name()).put("reason",reason)
            .put("stage",draft?"REQUESTED":"EXECUTING").put("source","CRM").put("actionKind","ORDER_EDIT")
            .put("confirmedAs",authority);
        detail.setAll(project(record,List.of("amendmentId","proposalId")));
        OrderChangeAudit.execution(detail,ctx.order(),ctx.before(),effective);
        String action=draft?"管理员代拟订单修改：":ctx.creator().isCreator(actor)?"提交人确认修改并换单：":"管理员确认修改并换单：";
        db.audit(actor.name(),action+OrderNumbers.display(ctx.order()),detail);
      }
      return response;
    });
    if (!result.path("dispatch").asBoolean()) return result;
    String operation=prepared.path("id").asText();
    try { jst.dispatchConfirmedEdit(id,operation,actor); }
    catch (ApiException failure) {
      var outcome=progress(id,operation);
      if ("PENDING".equals(outcome.path("status").asText())) outcome.put("message","修改已确认，请在发货详情继续核对。"+failure.getMessage());
      return outcome;
    }
    return progress(id,operation);
  }

  private ObjectNode progress(String id, String operation) {
    var shipment=jst.externalApprovalRecord(id,false);
    var current=shipment==null ? null : shipment.path("amendment");
    var result=db.object().put("status","PENDING").put("message","已记录确认，正在核对聚水潭，请勿重复建单");
    if (current==null) return result;
    if (!operation.equals(current.path("id").asText())) {
      for (var previous:shipment.path("amendments")) if (operation.equals(previous.path("id").asText())) current=previous;
      if (!operation.equals(current.path("id").asText())) return result;
    }
    return switch (current.path("status").asText()) {
      case "COMPLETE" -> result.put("status","CONFIRMED").put("message","改后订单已推送并核对，聚水潭单号 "+current.path("newSoId").asText());
      case "AWAITING_FUNDS" -> result.put("status","AWAITING_FUNDS").put("message","旧单已取消，请在发货详情登记实际补收或退款后推送");
      case "FAILED","DRAFT","READY" -> result.put("message","已保存修改，尚未完成推送，请在发货详情继续处理");
      default -> result;
    };
  }
}
