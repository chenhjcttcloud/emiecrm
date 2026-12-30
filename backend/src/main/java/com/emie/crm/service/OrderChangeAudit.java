package com.emie.crm.service;

import static com.emie.crm.service.OrderEditorService.project;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;

/** Freeze the source of authority at submission. Never copy a Feishu form or ERP request into the audit. */
final class OrderChangeAudit {
  private static final List<String> TERMS = List.of("items","freight","freeAmount","total");
  private static final List<String> META = List.of("id","orderId","status","applicationStatus","instanceCode",
      "requestedBy","requesterDisplayName","signerName","confirmedAs","confirmed","reason","approvalMode",
      "actionLabel","changeId","fingerprint","createdAt","appliedAt","decidedAt");
  private static final List<String> CONTEXT = List.of("requestRole","orderNumber","submitterAccount",
      "submitterName","actionKind","productNames","changes");
  private OrderChangeAudit() {}

  static ObjectNode identity(CrmRepository db, JsonNode order, String role) {
    String id = order.path("id").asText();
    var result = JsonNodeFactory.instance.objectNode().put("orderNumber", OrderNumbers.display(order));
    if (!role.isBlank()) result.put("requestRole", role);
    var creator = OrderSubmitter.load(db, List.of(id)).get(id);
    if (creator != null) result.put("submitterAccount",creator.account()).put("submitterName",creator.label());
    return result;
  }

  // These fields let the normal audit visibility check validate the original shop as well as today's order.
  static ObjectNode scope(JsonNode order) {
    var result = project(order, List.of("id","type","taxDeclaration","source","accessShopId","accessShopEnvironment"));
    if (order.at("/approvalDraft/shopId").isValueNode())
      result.putObject("approvalDraft").set("shopId", order.at("/approvalDraft/shopId"));
    if (order.path("settlement").isObject())
      result.set("settlement",project(order.path("settlement"),List.of("shopIds","environment")));
    return result;
  }

  static void capture(CrmRepository db, Actor actor, JsonNode order, ObjectNode approval, JsonNode proposal, JsonNode products) {
    var context = identity(db,order,actor.role());
    context.set("scope",scope(order));
    if (proposal != null && "REMARK_ONLY".equals(proposal.path("approvalMode").asText())) {
      context.put("actionKind","REMARK");
      diff(context.putArray("changes"),proposal.path("before"),proposal.path("after"),List.of("remark"));
    }
    if (proposal != null && "SHIPMENT_ACTION".equals(proposal.path("approvalMode").asText())) {
      String kind = proposal.path("kind").asText();
      context.put("actionKind",kind);
      var before = proposal.path("before");
      var after = proposal.path("after");
      var changes = context.putArray("changes");
      if ("ADDRESS".equals(kind)) {
        for (String field : JushuitanService.RECIPIENT_FIELDS.values()) {
          if (!before.path(field).equals(after.path(field)))
            changes.addObject().put("field",field).put("before","***").put("after","***");
        }
      } else if ("REMARK".equals(kind)) diff(changes,before,after,List.of("remark"));
      else if ("AMEND".equals(kind)) diff(changes,before,after,List.of("wms_co_id"));
    }
    if (CreditOrderEdit.requested(approval) || "AMEND".equals(context.path("actionKind").asText())) {
      var catalog = context.putObject("productNames");
      for (String key : List.of("beforeOrder","effectiveOrder"))
        for (var product : JushuitanCreditPushPolicy.products(approval.path(key),products))
          catalog.set(product.path("id").asText(),project(product,List.of("name","model","jstSku")));
    }
    approval.set("auditContext",context);
  }

  private static void diff(ArrayNode changes, JsonNode before, JsonNode after, List<String> fields) {
    for (String field : fields) {
      if (FeishuChangeVerification.sameFields(before.path(field),after.path(field))) continue;
      var change = changes.addObject().put("field",field);
      change.set("before",before.get(field));
      change.set("after",after.get(field));
    }
  }

  private static ArrayNode files(JsonNode attachments) {
    var files = JsonNodeFactory.instance.arrayNode();
    for (var image : attachments) {
      var file = files.addObject().put("name",image.path("name").asText());
      file.put("reference",OrderEditorService.token(image).substring(4,16));
    }
    return files;
  }

  // Persist only meaningful transitions. Polling, archiving or changing a message must not duplicate entries.
  static void shipmentTransitions(CrmRepository db, JsonNode previous, JsonNode record) {
    if (previous == null) return;
    for (String key : List.of("change", "amendment")) {
      var operation = record.path(key);
      var prior = previous.path(key);
      if (operation.path("id").asText().isBlank() || (operation.path("id").equals(prior.path("id"))
          && operation.path("status").equals(prior.path("status")) && operation.path("crmResult").equals(prior.path("crmResult")))) continue;
      boolean amendment = "amendment".equals(key);
      String status = operation.path("status").asText();
      String stage = switch (status) {
        case "PENDING", "SUBMITTING", "DRAFT" -> "EXECUTING";
        case "READY", "AWAITING_FUNDS" -> operation.path("id").equals(prior.path("id")) ? "" : "EXECUTING";
        case "COMPLETE", "CONFIRMED" -> "CONFIRMED";
        case "REJECTED", "UNKNOWN", "FAILED", "ABANDONED" -> status;
        default -> "";
      };
      if (stage.isEmpty()) continue;
      var approval = record.path("externalApproval");
      String orderId = record.path("orderId").asText();
      String operator = operation.path("executedBy").asText(operation.path("operator").asText());
      ObjectNode detail;
      if (operation.path("submitterConfirmed").booleanValue()) {
        var order = record.path("snapshot");
        boolean completed = "COMPLETE".equals(status);
        String requester = operation.path("requestedBy").asText(operation.path("operator").asText());
        String authority = operation.path("confirmedAs").asText("ORDER_CREATOR");
        detail=db.object().put("orderNumber",OrderNumbers.display(order)).put("stage",stage)
            .put("confirmedAs",authority).put("actionKind",amendment?"AMEND":"CANCEL")
            .put("actionLabel",amendment?("ADMIN".equals(authority)?"管理员":"提交人")+"确认商品换单":"换单时取消旧发货单")
            .put("requestedBy",requester).put("submitterAccount",operation.path("submitterAccount").asText(requester))
            .put("requestRole",operation.path("operatorRole").asText()).put("reason",operation.path("reason").asText())
            .put("confirmationId",operation.path("confirmationId").asText());
        detail.set("before",scope(order));
        if (amendment && completed) execution(detail,order,operation.path("before"),operation.path("effectiveOrder"));
        if (amendment) detail.setAll(project(operation,List.of("oldOId","newOId")));
      } else if (operation.path("cancelCrm").asBoolean() && Set.of("ORDER_CREATOR","ADMIN").contains(operation.path("confirmedBy").asText())) {
        var order = record.path("snapshot");
        detail = db.object().put("orderNumber",OrderNumbers.display(order)).put("stage",stage)
            .put("confirmedAs",operation.path("confirmedBy").asText()).put("actionKind","CANCEL").put("requestedBy",operator)
            .put("submitterAccount",operation.path("submitterAccount").asText(operator)).put("requestRole",operation.path("operatorRole").asText())
            .put("reason",operation.path("reason").asText());
        detail.set("before",scope(order));
        if (operation.hasNonNull("crmResult")) detail.set("crmResult",operation.path("crmResult"));
      } else {
        if (operation.at("/approval/id").asText().isBlank() || !operation.at("/approval/id").equals(approval.path("id"))) continue;
        detail = details(approval,stage);
        // Cancelling the old shipment does not mean the replacement has taken effect.
        if (!amendment && "AMEND".equals(approval.at("/action/kind").asText())) {
          detail.remove(List.of("changes","after","proposed","productNames"));
          detail.put("actionKind","CANCEL").put("actionLabel","换单时取消旧发货单");
        }
        detail.remove(List.of("applicationStatus","appliedAt"));
      }
      detail.put("type","JST_SHIPMENT_CHANGE").put("source","JUSHUITAN").put("orderId",orderId)
          .put("operationId",operation.path("id").asText()).put("operationStatus",status)
          .put("operator",operator).put("soId",record.path("soId").asText());
      if (amendment) detail.setAll(project(operation,List.of("oldSoId","newSoId","manualCancellation")));
      db.audit(operator,"聚水潭发货变更：" + detail.path("orderNumber").asText(orderId),detail);
    }
  }

  // The original observation and addresses stay in the shipment journal. Link by event ID.
  static ObjectNode externalEvent(JsonNode record, JsonNode event) {
    var approval = record.path("externalApproval");
    String type = event.path("type").asText();
    String mode = approval.path("approvalMode").asText();
    var detail = JsonNodeFactory.instance.objectNode();
    if (approval.hasNonNull("changeId") && approval.path("changeId").equals(event.path("changeId"))) {
      if ("REVIEWED".equals(type) || "AUTHORIZED".equals(type)) {
        detail = details(approval,"APPLICATION");
      } else if ("CONFIRMED".equals(type) && ("REMARK_ONLY".equals(mode) || "FULL_PAYMENT".equals(mode))
          && approval.hasNonNull("id") && approval.path("id").equals(event.at("/difference/approval/id"))) {
        detail = details(approval,"CONFIRMED");
        if ("FULL_PAYMENT".equals(mode)) detail.put("operator",event.path("operator").asText());
      }
    }
    detail.put("type","JST_EXTERNAL_CHANGE").put("source","JUSHUITAN").put("orderId",record.path("orderId").asText());
    detail.set("entry",project(event,List.of("id","type","time","operator","operatorSource","orderId","soId",
        "oId","environment","changeId","changeSource","erpOperatorKnown")));
    if (!detail.hasNonNull("orderNumber")) detail.put("orderNumber",OrderNumbers.display(record.path("snapshot")));
    return detail;
  }

  static void execution(ObjectNode detail, JsonNode order, JsonNode previous, JsonNode effective) {
    var before = scope(order);
    var after = before.deepCopy();
    before.setAll(project(previous,TERMS));
    after.setAll(project(effective,TERMS));
    detail.set("before",before);
    detail.set("after",after);
    diff(detail.withArray("changes"),before,after,TERMS);
  }

  static ObjectNode details(JsonNode approval, String stage) {
    boolean external = approval.hasNonNull("approvalMode");
    boolean edit = "ORDER_EDIT".equals(approval.path("kind").asText());
    var context = approval.path("auditContext");
    var detail = project(approval,META);
    detail.setAll(project(context,CONTEXT));
    detail.put("type",external ? "JST_EXTERNAL_CHANGE_APPROVAL" : edit ? "ORDER_EDIT_APPROVAL" : "ORDER_NOTES_APPROVAL")
        .put("source",external ? "FEISHU_APPROVAL" : "CRM").put("stage",stage);
    if (approval.has("productNames")) detail.set("productNames",approval.path("productNames").deepCopy());
    boolean commercial = edit || CreditOrderEdit.requested(approval) || "AMEND".equals(detail.path("actionKind").asText());
    var before = scope(context.path("scope"));
    if (external && !commercial) {
      if (!before.isEmpty()) detail.set("before",before);
      return detail;
    }
    var after = before.deepCopy();
    var changes = detail.withArray("changes");
    if (commercial) {
      before.setAll(project(approval.path("beforeOrder"),TERMS));
      after.setAll(project(approval.path(external ? "effectiveOrder" : "proposedOrder"),TERMS));
      diff(changes,before,after,TERMS);
    } else {
      before.put("note",approval.path("previousNote").asText()).set("attachments",files(approval.path("previousAttachments")));
      after.put("note",approval.path("proposedNote").asText()).set("attachments",files(approval.path("attachments")));
      diff(changes,before,after,List.of("note","attachments"));
    }
    detail.set("before",before);
    boolean applied = "CONFIRMED".equals(stage) || ("DECISION".equals(stage) && "APPLIED".equals(approval.path("applicationStatus").asText()));
    detail.set(applied ? "after" : "proposed",after);
    return detail;
  }
}
