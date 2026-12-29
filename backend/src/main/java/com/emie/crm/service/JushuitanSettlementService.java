package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.service.JushuitanDocumentService.SettlementBuyer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class JushuitanSettlementService {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private final CrmRepository db;
  private final JushuitanDocumentService documents;
  private final TransactionTemplate transactions;
  private final FeishuSalesApprovalService approvals;

  public JushuitanSettlementService(CrmRepository db, JushuitanDocumentService documents,
                                   PlatformTransactionManager manager, FeishuSalesApprovalService approvals) {
    this.db = db;
    this.documents = documents;
    this.transactions = new TransactionTemplate(manager);
    this.approvals = approvals;
  }

  public record Preview(List<JushuitanDocumentService.Sale> sales, BigDecimal erpAmount) {}

  public List<JushuitanDocumentService.Sale> candidates(JsonNode body, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    documents.requireShop(JushuitanDocumentService.shopIdentifier(body.path("shopId")), actor);
    var period = period(body);
    var start = date(period.path("periodStart").asText());
    var end = date(period.path("periodEnd").asText());
    var searchStart = date(body.path("searchStart").asText(start.toString()));
    var searchEnd = date(body.path("searchEnd").asText(end.toString()));
    require(!searchStart.isBefore(start) && !searchEnd.isAfter(end) && !searchEnd.isBefore(searchStart)
        && searchEnd.isBefore(searchStart.plusDays(31)), "查询日期须在发货账期内，每次最多查询31天");
    return documents.settlementCandidates(body.path("shopId"), searchStart, searchEnd, buyer(body));
  }

  public Preview preview(JsonNode body, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    documents.requireSaleShops(body.path("sales"), actor);
    return verify(body.path("sales"), period(body), buyer(body));
  }

  private SettlementBuyer buyer(JsonNode body) {
    String customerId = body.path("customerId").asText("");
    require(!customerId.isBlank(), "请选择付款客户");
    return documents.settlementBuyer(db.customers(), customerId);
  }

  private Preview verify(JsonNode requested, ObjectNode period, SettlementBuyer buyer) {
    var sales = documents.verifySales(requested, buyer);
    JushuitanDocumentService.requireSettlementPeriod(sales, period);
    return new Preview(sales, JushuitanDocumentService.totalAmount(sales));
  }

  public ObjectNode create(JsonNode body, Actor actor) {
    actor.require("business.read");
    actor.require("business.write");
    String requestId = body.path("approvalRequestId").asText();
    require(requestId.matches("[A-Za-z0-9_-]{16,128}"), "审批提交请求编号缺失或无效，请重新打开结算补录");
    String id = "JS-" + requestId;
    var existing = approvals.existingSettlement(id, requestId, actor);
    if (existing != null) {
      JushuitanOrderAccess.requireOrder(existing.path("state"), id, actor);
      return existing;
    }
    documents.requireSaleShops(body.path("sales"), actor);
    var prepared = approvals.prepareSettlement(actor);
    require(body.path("customerConfirmed").isBoolean() && body.path("customerConfirmed").asBoolean(),
        "请确认所有销售单均属于所选付款客户");
    var period = period(body);
    var total = amount(body.path("total"));
    var buyer = buyer(body);
    String note = body.path("note").asText().trim();
    String adjustment = body.path("adjustmentReason").asText().trim();
    require(note.length() <= 500 && adjustment.length() <= 500, "备注及差额说明最多500字");
    var verified = verify(body.path("sales"), period, buyer);
    var expected = body.path("expectedErpAmount");
    require(verified.erpAmount() == null ? expected.isNull()
        : expected.isNumber() && expected.decimalValue().compareTo(verified.erpAmount()) == 0,
        "聚水潭销售单金额已变化，请重新核验");
    require(verified.erpAmount() != null && total.compareTo(verified.erpAmount()) == 0
        || !adjustment.isBlank(), "请填写结算金额与聚水潭合计的差额说明");
    period.put("adjustmentReason", adjustment);
    period.put("erpAmount", verified.erpAmount());
    documents.bindSettlementShops(period, verified.sales());

    var result = transactions.execute(transaction -> {
      var state = db.state(true);
      require(state.isObject() && state.path("orders").isArray(), "请先初始化 CRM 业务数据");
      var duplicate = approvals.existingSettlement(state, id, requestId, prepared.openId());
      if (duplicate != null) {
        JushuitanOrderAccess.requireOrder(state, id, actor);
        return duplicate;
      }
      if (!buyer.equals(documents.settlementBuyer(state.path("customers"), buyer.customerId())))
        throw new ApiException(409, "付款客户或聚水潭买家关联已更新，请重新查询");
      var next = (ObjectNode) state.deepCopy();
      String now = CrmRepository.now();
      String owner;
      if (body.has("owner")) {
        var selected = body.path("owner");
        require(selected.isTextual() && !selected.asText().isBlank() && selected.asText().strip().length() <= 100,
            "请选择有效签单人");
        owner = selected.asText().strip();
      } else {
        var profiles = db.rows("SELECT display_name FROM user_profiles WHERE name=?", actor.name());
        owner = profiles.isEmpty() ? actor.name() : profiles.getFirst().get("display_name").toString();
      }
      var order = db.object().put("id", id).put("type", "销售订单")
          .put("source", JushuitanDocumentService.SETTLEMENT_SOURCE)
          .put("customerId", buyer.customerId()).put("customer", buyer.name())
          .put("owner", owner).put("note", note).put("paid", 0).put("total", total)
          .put("approvalRequestId", requestId)
          .put("status", "审批中").put("created", now).put("updated", now);
      order.putArray("items");
      order.set("settlement", period);
      order.put("orderNumber", OrderNumberService.reserveForSettlement(db, state, requestId, id, actor));
      next.withArray("orders").insert(0, order);
      SettlementOrderNumbers.assignMissing(next);
      next.put("revision", state.path("revision").asLong() + 1);
      documents.saveSettlementSales(id, verified.sales(), actor);
      db.state(next);
      var detail = db.object().put("type", "JST_SETTLEMENT_CREATED").put("source", "CRM").put("orderId", id);
      detail.set("after", order);
      db.audit(actor.name(), "新建聚水潭结算补录单", detail);
      return approvals.queueSettlement(next, order, body.path("approval"), actor, prepared);
    });
    approvals.dispatchQueued(id);
    return result;
  }

  private ObjectNode period(JsonNode input) {
    String cycle = input.path("cycle").asText();
    require(List.of("day", "month").contains(cycle), "请选择日结或月结");
    LocalDate start = date(input.path("periodStart").asText());
    LocalDate end = date(input.path("periodEnd").asText());
    require(!start.isAfter(end) && !end.isAfter(LocalDate.now(SHANGHAI)), "结算期间须有效，且不能晚于今天");
    if (cycle.equals("month"))
      require(start.getDayOfMonth() == 1 && end.equals(YearMonth.from(start).atEndOfMonth()),
          "月结须选择完整自然月");
    return db.object().put("cycle", cycle).put("periodStart", start.toString()).put("periodEnd", end.toString());
  }

  private static BigDecimal amount(JsonNode value) {
    String raw = value.asText();
    require(raw.matches("[0-9]{1,12}(\\.[0-9]{1,2})?"), "结算金额最多两位小数");
    BigDecimal amount = new BigDecimal(raw);
    require(amount.signum() > 0, "结算金额须大于零");
    return amount;
  }

  static LocalDate date(String value) {
    try {
      require(value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"), "请选择有效日期");
      LocalDate result = LocalDate.parse(value);
      require(result.getYear() >= 2000, "请选择有效日期");
      return result;
    } catch (DateTimeParseException error) {
      throw new ApiException("请选择有效日期");
    }
  }

  static String receivedOn(String value) {
    LocalDate received = date(value);
    require(!received.isAfter(LocalDate.now(SHANGHAI)), "到账日期不能晚于今天");
    return received.toString();
  }

}
