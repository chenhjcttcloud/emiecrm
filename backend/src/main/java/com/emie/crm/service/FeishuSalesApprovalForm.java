package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolves domestic template widget IDs by their labels, never by guessed fixed IDs. */
public final class FeishuSalesApprovalForm {
  private static final BigDecimal MAX_MONEY = new BigDecimal("999999999999.99");
  private static final BigDecimal MAX_QUANTITY = new BigDecimal("1000000000");
  private static final Map<String, String> FIELDS = Map.ofEntries(
      Map.entry("订单编号", "id"), Map.entry("CRM订单编号", "id"), Map.entry("订单类型", "type"),
      Map.entry("签单人", "owner"), Map.entry("客户名称", "customer"), Map.entry("客户", "customer"),
      Map.entry("订单总额", "total"), Map.entry("订单总金额", "total"), Map.entry("总金额", "total"),
      Map.entry("预收款金额", "total"), Map.entry("应付金额", "total"), Map.entry("运费", "freight"), Map.entry("备注", "note"),
      Map.entry("订单产品明细", "items"), Map.entry("产品明细", "items"), Map.entry("商品清单", "items"),
      Map.entry("收货人", "recipientName"), Map.entry("收货电话", "recipientPhone"), Map.entry("收货地址", "recipientAddress"));
  private static final Map<String, String> LINE_FIELDS = Map.ofEntries(
      Map.entry("产品名称", "name"), Map.entry("商品名称", "name"), Map.entry("SKU", "sku"),
      Map.entry("产品代码", "sku"), Map.entry("规格型号", "model"), Map.entry("数量", "qty"),
      Map.entry("销售价", "price"), Map.entry("单价", "price"), Map.entry("销售单价", "price"),
      Map.entry("总金额", "subtotal"), Map.entry("小计", "subtotal"), Map.entry("销售小计", "subtotal"),
      Map.entry("折扣", "discount"));

  private FeishuSalesApprovalForm() {}

  /** A signer-initiated proposal can precede any matching change in the warehouse system. */
  static ArrayNode buildOrderEdit(ObjectMapper mapper, JsonNode definition, JsonNode before, JsonNode candidate,
      JsonNode products, String reason, String ownerOpenId, boolean erpBound) {
    require(JushuitanCreditPushPolicy.ordinary(candidate) && before.path("id").equals(candidate.path("id")),
        "请核对原销售订单及修改内容");
    require(!reason.isBlank() && reason.length() <= 200, "请填写变更原因（不超过200字）");
    var total = decimal(candidate.path("total"), "修改后应付金额", MAX_MONEY, 2);
    var freight = BusinessService.freight(candidate);
    var discount = candidate.has("freeAmount") ? decimal(candidate.path("freeAmount"), "订单优惠", MAX_MONEY, 2)
        : BigDecimal.ZERO;
    // The original sales template validates goods + freight. Show the order-level discount separately.
    ObjectNode sale = candidate.deepCopy();
    sale.remove("freeAmount");
    sale.put("total", total.add(discount));
    ObjectNode input = sale.path("approvalDraft").isObject() ? sale.path("approvalDraft").deepCopy() : mapper.createObjectNode();
    var discounts = input.putArray("discounts");
    sale.path("items").forEach(ignored -> discounts.add(0));
    var form = build(mapper, definition, sale, products, input, ownerOpenId);
    var catalog = new HashMap<String, JsonNode>();
    products.forEach(product -> catalog.put(product.path("id").asText(), product));
    String note = "CRM 销售订单修改审批 · " + OrderNumbers.display(before)
        + "\n原订单审批和实际收款记录保留。"
        + (erpBound ? "审批通过且聚水潭订单核对一致后，更新执行明细和应收。不会自动取消或重推订单。"
            : "审批通过并核对原单后，更新商品明细和应收。不会自动发货。")
        + "\n修改原因：" + reason
        + "\n修改前商品" + orderEditLines(before, catalog)
        + "\n原运费 " + BusinessService.freight(before).toPlainString() + " 元，原应付 "
        + decimal(before.path("total"), "原应付金额", MAX_MONEY, 2).toPlainString() + " 元"
        + "\n修改后商品" + orderEditLines(candidate, catalog)
        + "\n商品小计 " + total.add(discount).subtract(freight).toPlainString() + " 元，运费 " + freight.toPlainString()
        + " 元，订单优惠不变 " + discount.toPlainString() + " 元"
        + "\n修改后应付 " + total.toPlainString() + " 元，实际已收 "
        + decimal(candidate.path("paid"), "实际已收金额", MAX_MONEY, 2).toPlainString() + " 元";
    require(note.length() <= 5000, "商品修改对照超过飞书备注长度，请核对明细及修改原因");
    boolean noted = false;
    for (var widget : widgets(mapper, definition)) {
      String key = FIELDS.get(widget.path("name").asText().strip());
      for (var field : form) if (widget.path("id").equals(field.path("id"))) {
        if ("total".equals(key)) ((ObjectNode) field).put("value", total);
        if ("note".equals(key)) {
          ((ObjectNode) field).put("value", note);
          noted = true;
        }
      }
    }
    require(noted, "飞书审批模板须包含备注以展示订单修改前后明细");
    return form;
  }

  private static String orderEditLines(JsonNode order, Map<String, JsonNode> catalog) {
    var lines = new StringBuilder();
    for (var line : order.path("items")) {
      String id = line.path("product").asText();
      var product = catalog.getOrDefault(id, line);
      lines.append("\n").append(product.path("name").asText(id)).append("（")
          .append(product.path("jstSku").asText(line.path("sku").asText(id))).append("） × ")
          .append(decimal(line.path("qty"), "数量", MAX_QUANTITY, 6).toPlainString()).append("，单价 ")
          .append(decimal(line.path("price"), "商品单价", MAX_MONEY, 6).toPlainString()).append(" 元");
    }
    require(!lines.isEmpty(), "订单缺少可核对的商品明细");
    return lines.toString();
  }

  /** Displays an ERP observation or a proposed CRM action without dispatching a shipping instruction. */
  public static ArrayNode buildExternalChange(ObjectMapper mapper, JsonNode definition, JsonNode beforeOrder,
      JsonNode effectiveOrder, JsonNode products, JsonNode change, String ownerOpenId) {
    String mode = change.path("approvalMode").asText("EXECUTION");
    boolean credit = effectiveOrder.at("/approvalDraft/creditFulfillment").asBoolean();
    boolean shipmentAction = "SHIPMENT_ACTION".equals(mode);
    var before = change.path("before");
    var after = change.path("after");
    require(JushuitanCreditPushPolicy.ordinary(effectiveOrder)
        && !mode.equals(credit ? "FULL_PAYMENT" : "EXECUTION"), "变更审批方式与原销售订单不一致");
    String effect = switch (mode) {
      case "EXECUTION" -> "审批通过后只更新CRM当前执行内容与应收。实收不变，不登记补收，不再次推送聚水潭。";
      case "FULL_PAYMENT" -> "审批通过后仍须在 CRM 确认采纳变更。如有差额，须先实际补收或退款并登记流水。审批不自动更改实收。";
      case "REMARK_ONLY" -> "订单已有出库记录。审批通过后仅采纳发货备注，商品、收货资料、应收和实收均不变。";
      case "REVIEW_ONLY" -> "订单已有出库记录。审批通过仅记录核对结果，不自动修改执行内容、应收或实收。请与仓库和财务核实发货、售后及退款事项。";
      case "SHIPMENT_ACTION" -> {
        String label = change.path("actionLabel").asText("").strip();
        require(!label.isBlank() && before.path("wms_co_id").asLong() > 0 && after.path("wms_co_id").asLong() > 0,
            "发货变更申请缺少操作或仓库编号");
        yield label + "\n此申请由 CRM 发起，审批通过后仍需在发货详情执行，不自动修改实际收款。"
            + "\n变更前仓库 " + before.path("wms_co_id").asText() + "，变更后仓库 " + after.path("wms_co_id").asText();
      }
      default -> throw new ApiException("无法识别变更审批方式，请重新核对");
    };
    var total = decimal(effectiveOrder.path("total"), "变更后应付金额", MAX_MONEY, 2);
    var paid = decimal(effectiveOrder.path("paid"), "实际已收金额", MAX_MONEY, 2);
    // Original contracts may omit freight and discount fields. Preserve the contract in these modes.
    var costs = shipmentAction || mode.equals("REMARK_ONLY") ? after : effectiveOrder;
    var freight = shipmentAction && !costs.has("freight") ? BigDecimal.ZERO
        : decimal(costs.path("freight"), "运费", MAX_MONEY, 2);
    String discountField = costs == after ? "free_amount" : "freeAmount";
    var discount = shipmentAction && !costs.has(discountField) ? BigDecimal.ZERO
        : decimal(costs.path(discountField), "订单优惠", MAX_MONEY, 2);
    BigDecimal subtotal = BigDecimal.ZERO;
    for (var line : effectiveOrder.path("items"))
      subtotal = subtotal.add(decimal(line.path("qty"), "商品数量", MAX_QUANTITY, 6)
          .multiply(decimal(line.path("price"), "商品单价", MAX_MONEY, 6)));
    subtotal = subtotal.setScale(2, RoundingMode.HALF_UP);
    require(subtotal.add(freight).subtract(discount).compareTo(total) == 0, "变更后商品、运费、优惠与应付金额不一致");
    require(!change.path("id").asText().isBlank() && !change.path("fingerprint").asText().isBlank(), "变更审批缺少已核验的差异版本");
    boolean hasNote = false;
    for (var widget : widgets(mapper, definition)) hasNote |= "note".equals(FIELDS.get(widget.path("name").asText().strip()));
    require(hasNote, "变更审批模板须包含备注，以完整展示运费与变更前后内容");

    // Reuse the validated product widgets without inventing an inventory SKU for freight.
    ObjectNode merchandise = effectiveOrder.deepCopy();
    merchandise.remove(List.of("freight", "freeAmount"));
    merchandise.put("total", subtotal);
    merchandise.withObject("approvalDraft").put("creditFulfillment", false);
    ObjectNode input = merchandise.withObject("approvalDraft").deepCopy();
    // Manual shipment data may only exist in the ERP request. Fill approval widgets without editing the contract.
    if (!credit || shipmentAction || "REMARK_ONLY".equals(mode)) ExternalCreditChange.copyRecipient(input, after);
    String recipientAddress = JushuitanCreditPushPolicy.fullAddress(input);
    input.put("recipientAddress", recipientAddress);
    var discounts = input.putArray("discounts");
    effectiveOrder.path("items").forEach(ignored -> discounts.add(BigDecimal.ZERO));
    var form = build(mapper, definition, merchandise, products, input, ownerOpenId);
    String note = (credit ? "账期" : "全款") + "订单变更审批（原订单审批和真实收款记录保留）\n" + effect
        + "\nCRM 订单：" + OrderNumbers.display(effectiveOrder)
        + "\n变更编号：" + change.path("id").asText() + "\n差异版本：" + change.path("fingerprint").asText()
        + "\n变更前应付：" + beforeOrder.path("total").asText() + " 元；变更后应付：" + total.toPlainString() + " 元"
        + "\n实际已收 " + paid.toPlainString() + " 元"
        + "\n变更前商品" + changeItems(before)
        + "\n变更后商品" + changeItems(after)
        + "\n商品小计：" + subtotal.toPlainString() + " 元；运费：" + freight.toPlainString()
        + " 元；订单优惠：" + discount.toPlainString() + " 元"
        + "\n原运费：" + change.path("before").path("freight").asText("0")
        + " 元；原订单优惠：" + change.path("before").path("free_amount").asText("0") + " 元"
        + "\n原收货人：" + change.path("before").path("receiver_name").asText()
        + "；现收货人：" + input.path("recipientName").asText()
        + "\n原收货电话 " + phone(before)
        + "\n现收货电话：" + input.path("recipientPhone").asText()
        + (!before.path("receiver_phone").equals(after.path("receiver_phone"))
            ? "\n原固定电话 " + textOrEmpty(before.path("receiver_phone")) + "，现固定电话 " + textOrEmpty(after.path("receiver_phone")) : "")
        + "\n原收货地址：" + change.path("before").path("receiver_state").asText()
        + change.path("before").path("receiver_city").asText() + change.path("before").path("receiver_district").asText()
        + change.path("before").path("receiver_address").asText()
        + "\n现收货地址：" + recipientAddress
        + "\n原发货备注 " + textOrEmpty(before.path("remark"))
        + "\n现发货备注 " + textOrEmpty(after.path("remark"))
        + "\n申请说明：" + change.path("reason").asText()
        + (shipmentAction ? "\n变更后商品和收货资料为申请内容，以审批通过后的执行结果为准。"
            : "\n商品单价为聚水潭当前执行价，运费和订单优惠独立列示。");
    require(note.length() <= 5000, "变更说明过长，请先核对收货信息或备注");
    for (var widget : widgets(mapper, definition)) {
      String key = FIELDS.get(widget.path("name").asText().strip());
      for (var value : form) if (widget.path("id").equals(value.path("id"))) {
        if ("total".equals(key)) ((ObjectNode) value).put("value", total);
        if ("freight".equals(key)) ((ObjectNode) value).put("value", freight);
        if ("note".equals(key)) ((ObjectNode) value).put("value", note);
      }
    }
    return form;
  }

  private static String changeItems(JsonNode side) {
    var lines = new StringBuilder();
    for (var item : side.path("items")) {
      lines.append("\n").append(item.path("sku_id").asText()).append(" × ").append(item.path("qty").asText())
          .append("，单价 ").append(item.path("price").asText()).append(" 元，金额 ")
          .append(item.path("amount").asText()).append(" 元");
    }
    require(!lines.isEmpty(), "变更审批缺少商品对照明细，请重新核对");
    return lines.toString();
  }

  private static String phone(JsonNode info) {
    return info.path("receiver_mobile").asText().isBlank()
        ? info.path("receiver_phone").asText() : info.path("receiver_mobile").asText();
  }

  private static String textOrEmpty(JsonNode field) {
    return field.asText("").isBlank() ? "（空）" : field.asText();
  }

  static boolean usesDedicatedPrepaymentForm(ObjectMapper mapper, JsonNode definition) {
    for (var widget : widgets(mapper, definition))
      if ("收款金额（元）".equals(widget.path("name").asText().strip())) return true;
    return false;
  }

  public static ArrayNode build(ObjectMapper mapper, JsonNode definition, JsonNode order, JsonNode products, JsonNode input) {
    return build(mapper, definition, order, products, input, "");
  }

  public static ArrayNode build(ObjectMapper mapper, JsonNode definition, JsonNode order, JsonNode products,
      JsonNode input, String ownerOpenId) {
    return build(mapper, definition, order, products, input, ownerOpenId, false);
  }

  private static ArrayNode build(ObjectMapper mapper, JsonNode definition, JsonNode order, JsonNode products,
      JsonNode input, String ownerOpenId, boolean settlementSummary) {
    boolean domesticSale = !settlementSummary && JushuitanCreditPushPolicy.ordinary(order);
    var freight = BusinessService.freight(order);
    require(domesticSale || freight.signum() == 0, "仅普通国内销售订单可填写运费");
    if (domesticSale) require(!order.hasNonNull("freeAmount"), "聚水潭执行版本的订单优惠须通过变更审批核对");
    if (JushuitanDocumentService.isSettlement(order))
      return buildSettlement(mapper, definition, order, ownerOpenId);
    boolean prepayment = "预收款订单".equals(order.path("type").asText());
    require(prepayment || Set.of("销售订单", "海外提货单").contains(order.path("type").asText()), "仅销售订单、海外提货单和预收款可发起飞书审批");
    if (prepayment) input = PrepaymentPaymentDetails.approval(order, input);
    if (prepayment && usesDedicatedPrepaymentForm(mapper, definition))
      return FeishuPrepaymentApprovalForm.build(mapper, definition, order, products, input, ownerOpenId);
    var widgets = widgets(mapper, definition);
    var seen = new HashSet<String>();
    var mapped = new HashSet<String>();
    for (var widget : widgets) {
      validateId(widget, seen);
      String key = FIELDS.get(widget.path("name").asText().strip());
      if (key == null) {
        if (prepayment && FeishuApprovalEvidence.widget(widget)) continue;
        requireOptional(widget);
        continue;
      }
      mapped.add(key);
    }
    require(mapped.containsAll(Set.of("customer", "total")) && (mapped.contains("id") || mapped.contains("note"))
        && (prepayment || mapped.contains("items")), "飞书审批模板须包含客户、订单金额、订单编号或备注及产品明细，请管理员核对模板");
    if (prepayment && PrepaymentPaymentDetails.hasDetails(order))
      require(mapped.contains("note"), "预收款明细需在飞书审批备注中完整展示，请管理员核对模板");
    var warehouse = OrderWarehouse.planned(order);
    if (warehouse.selected()) {
      require(mapped.contains("note"), "所选计划发货仓库需在飞书审批备注中展示，请管理员核对模板");
      require(!warehouse.name().isBlank(), "计划发货仓库名称尚未核验，请重新提交");
    }
    boolean credit = JushuitanCreditPushPolicy.optedIn(order);
    if (credit) require(mapped.contains("note"), "账期推送须在飞书审批备注中展示店铺及挂账口径，请管理员核对模板");
    JushuitanCreditPushPolicy.validateSubmission(order);
    boolean logisticsPlan = !settlementSummary && "销售订单".equals(order.path("type").asText());
    var logistics = logisticsPlan ? JushuitanLogistics.selection(order.path("approvalDraft"), true) : null;
    if (logistics != null && logistics.carrier())
      require(mapped.contains("note"), "所选计划物流需在飞书审批备注中展示，请管理员核对模板");
    var total = decimal(order.path("total"), "订单金额", MAX_MONEY, 2);
    if (freight.signum() > 0)
      require(mapped.contains("freight") || mapped.contains("note"), "飞书审批模板须包含运费或备注，以展示客户承担的运费");
    var lines = order.path("items");
    require(lines.isArray() && (prepayment || !lines.isEmpty()), "订单产品明细无效");
    var catalog = new HashMap<String, JsonNode>();
    products.forEach(product -> catalog.put(product.path("id").asText(), product));
    BigDecimal sum = BigDecimal.ZERO;
    for (var line : lines) {
      require(catalog.containsKey(line.path("product").asText()), "审批订单包含不存在的商品");
      var qty = decimal(line.path("qty"), "商品数量", MAX_QUANTITY, 6);
      require(qty.signum() > 0, "商品数量必须大于零");
      sum = sum.add(qty.multiply(decimal(line.path("price"), "销售价", MAX_MONEY, 6)));
    }
    var subtotal = sum.setScale(2, RoundingMode.HALF_UP);
    if (!prepayment) require(subtotal.add(freight).compareTo(total) == 0, "订单总额与商品小计加运费不一致");
    var form = mapper.createArrayNode();
    for (var widget : widgets) {
      String key = FIELDS.get(widget.path("name").asText().strip());
      if (key == null) continue;
      switch (key) {
        case "items" -> {
          requireType(widget, "fieldList");
          if (lines.isEmpty()) { requireOptional(widget); continue; }
          var details = mapper.createArrayNode();
          JsonNode children = widget.path("children");
          require(children.isArray(), "飞书产品明细模板格式无效");
          var childIds = new HashSet<String>();
          var childKeys = new HashSet<String>();
          for (var child : children) {
            validateId(child, childIds);
            String childKey = LINE_FIELDS.get(child.path("name").asText().strip());
            if (childKey == null) requireOptional(child); else childKeys.add(childKey);
          }
          require(childKeys.containsAll(Set.of("name", "qty", "price")), "飞书产品明细须包含产品名称、数量和销售价");
          boolean explicitDiscounts = false;
          for (var child : children)
            explicitDiscounts |= "discount".equals(LINE_FIELDS.get(child.path("name").asText().strip())) && child.path("required").asBoolean();
          if (explicitDiscounts || input.has("discounts"))
            require(input.path("discounts").isArray() && input.path("discounts").size() == lines.size(), "请逐项填写商品折扣");
          for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            var product = catalog.get(line.path("product").asText());
            var detail = details.addArray();
            for (var child : children) {
              String childKey = LINE_FIELDS.get(child.path("name").asText().strip());
              if (childKey == null) continue;
              switch (childKey) {
                case "name", "sku", "model" -> {
                  String value = childKey.equals("sku") ? product.path("jstSku").asText(product.path("code").asText())
                      : product.path(childKey).asText();
                  if (childKey.equals("sku") && value.isBlank()) value = product.path("code").asText();
                  if (value.isBlank() && !child.path("required").asBoolean()) continue;
                  writeText(detail, child, value);
                }
                case "qty" -> writeNumber(detail, child, decimal(line.path("qty"), "数量", MAX_QUANTITY, 6));
                case "price" -> writeNumber(detail, child, decimal(line.path("price"), "销售价", MAX_MONEY, 6));
                case "subtotal" -> writeNumber(detail, child, new BigDecimal(line.path("qty").asText())
                    .multiply(new BigDecimal(line.path("price").asText())).setScale(2, RoundingMode.HALF_UP));
                case "discount" -> writeNumber(detail, child, input.path("discounts").has(i)
                    ? decimal(input.path("discounts").get(i), "折扣", MAX_MONEY, 6) : BigDecimal.ZERO);
                default -> throw new IllegalStateException();
              }
            }
          }
          value(form, widget).set("value", details);
        }
        case "total" -> writeNumber(form, widget, total);
        case "freight" -> {
          if (domesticSale) writeNumber(form, widget, freight);
          else requireOptional(widget);
        }
        case "type" -> {
          if ("radioV2".equals(widget.path("type").asText())) {
            String selected = null;
            for (var option : widget.path("option"))
              if (order.path("type").asText().equals(option.path("text").asText())
                  || (prepayment && "预收款".equals(option.path("text").asText()))) {
                require(selected == null, "飞书审批模板的订单类型选项重复"); selected = option.path("value").asText();
              }
            require(selected != null && !selected.isBlank(), "飞书审批模板缺少所选订单类型");
            value(form, widget).put("value", selected);
          } else writeText(form, widget, order.path("type").asText());
        }
        case "owner" -> {
          if ("contact".equals(widget.path("type").asText())) {
            require(!ownerOpenId.isBlank(), "签单人尚未唯一绑定启用的飞书账号");
            value(form, widget).putArray("open_ids").add(ownerOpenId);
          } else writeText(form, widget, order.path("owner").asText());
        }
        case "id" -> writeText(form, widget, OrderNumbers.display(order));
        case "note" -> writeText(form, widget, "CRM 订单：" + OrderNumbers.display(order)
            + (OrderNumbers.display(order).equals(order.path("id").asText()) ? "" : "\n内部记录ID：" + order.path("id").asText())
            + (freight.signum() > 0 ? "\n商品小计：" + subtotal.toPlainString() + " 元；运费：" + freight.toPlainString()
                + " 元；应付金额：" + total.toPlainString() + " 元"
                + "\n聚水潭运费处理：" + FreightMode.label(order) : "")
            + (warehouse.selected() ? "\n计划发货仓库：" + warehouse.name() + "（" + warehouse.id() + "）" : "")
            + (logisticsPlan ? "\n计划物流：" + (logistics.carrier() ? logistics.company() + "（" + logistics.code() + "）" : "由仓库安排") : "")
            + (credit ? "\n聚水潭推送店铺：" + order.path("approvalDraft").path("shopName").asText("未选择")
                + "（" + order.path("approvalDraft").path("shopId").asText("待补齐") + "）"
                + "\n发货方式：按账期发货；正式提交即推送聚水潭，飞书审批并行；财务直接在聚水潭审核，ERP审核后发货。"
                + "\n收货人：" + order.path("approvalDraft").path("recipientName").asText().strip()
                + "；收货电话：" + order.path("approvalDraft").path("recipientPhone").asText().strip()
                + "\n收货地址：" + JushuitanCreditPushPolicy.fullAddress(order.path("approvalDraft"))
                + "\nERP结算口径：账期挂账（非实收），ERP付款状态显示已付；CRM实收与应收按真实收款独立记录，挂账不计入实收。" : "")
            + (prepayment && PrepaymentPaymentDetails.hasDetails(order) ? PrepaymentPaymentDetails.description(order) : "")
            + (order.path("note").asText().isBlank() ? "" : "\n" + order.path("note").asText()));
        case "recipientName", "recipientPhone", "recipientAddress" -> {
          String entered = (credit ? order.path("approvalDraft") : input).path(key).asText().strip();
          if (credit && key.equals("recipientAddress")) entered = JushuitanCreditPushPolicy.fullAddress(order.path("approvalDraft"));
          if (entered.isBlank()) { requireOptional(widget); continue; }
          int max = switch (key) { case "recipientName" -> 100; case "recipientPhone" -> 50; default -> 500; };
          require(entered.length() <= max, widget.path("name").asText() + "最多 " + max + " 字");
          writeText(form, widget, entered);
        }
        default -> writeText(form, widget, order.path(key).asText());
      }
    }
    if (prepayment) FeishuApprovalEvidence.append(mapper, definition, order.path("attachments"), form);
    return form;
  }

  /** A clearly labelled accounting summary, kept separate from CRM products and shipping instructions. */
  private static ArrayNode buildSettlement(ObjectMapper mapper, JsonNode definition, JsonNode order, String ownerOpenId) {
    require("销售订单".equals(order.path("type").asText()) && order.path("items").isArray()
        && order.path("items").isEmpty(), "结算补录单格式无效");
    var period = order.path("settlement");
    String cycle = period.path("cycle").asText();
    require(Set.of("day", "month").contains(cycle), "结算补录账期无效");
    var start = JushuitanSettlementService.date(period.path("periodStart").asText());
    var end = JushuitanSettlementService.date(period.path("periodEnd").asText());
    require(!end.isBefore(start), "结算补录账期无效");
    var sales = period.path("sales");
    require(sales.isArray() && !sales.isEmpty() && sales.size() <= JushuitanDocumentService.MAX_SETTLEMENT_SALES,
        "结算补录缺少已核验的聚水潭销售单快照，请核对关联单据后重新送审");
    boolean hasNote = false;
    for (var widget : widgets(mapper, definition)) hasNote |= "note".equals(FIELDS.get(widget.path("name").asText().strip()));
    require(hasNote, "结算补录审批模板须包含备注，以展示账期、关联销售单及差额说明");
    var total = decimal(order.path("total"), "结算金额", MAX_MONEY, 2);
    require(total.signum() > 0, "结算金额须大于零");
    var note = new StringBuilder("订单来源：聚水潭结算补录（已发货，无需再次发货）\n结算方式：")
        .append(cycle.equals("day") ? "日结" : "月结").append("\n结算期间：").append(start).append(" 至 ").append(end)
        .append("\n结算金额：").append(total.toPlainString()).append("\n聚水潭合计：")
        .append(period.hasNonNull("erpAmount") ? period.path("erpAmount").asText() : "未知，以差额说明为准")
        .append("\n差额说明：").append(period.path("adjustmentReason").asText().isBlank() ? "无" : period.path("adjustmentReason").asText())
        .append("\n关联销售单共 ").append(sales.size()).append(" 张（商品仅展示原单摘要，审批商品栏为结算汇总）：");
    int shown = 0;
    String omittedItems = "；商品摘要已截断（其余商品已省略），完整明细请在 CRM 关联单据查看。";
    for (var sale : sales) {
      require(!sale.path("id").asText().isBlank() && !sale.path("shopId").asText().isBlank(), "结算销售单快照缺少单号或店铺");
      var header = new StringBuilder("\n销售单 ").append(sale.path("id").asText()).append("；店铺 ").append(sale.path("shopId").asText())
          .append("；线上单号 ").append(sale.path("soId").asText()).append("；金额 ")
          .append(sale.hasNonNull("amount") ? sale.path("amount").asText() : "未知")
          .append("；原物流：").append(sale.path("logisticsCompany").asText().isBlank() ? "聚水潭未回传" : sale.path("logisticsCompany").asText())
          .append("；原运单：").append(sale.path("trackingNumber").asText().isBlank() ? "聚水潭未回传" : sale.path("trackingNumber").asText());
      if (note.length() + header.length() + omittedItems.length() > 3900) break;
      note.append(header);
      shown++;
      int itemBudget = Math.min(360, 3900 - note.length() - omittedItems.length());
      var itemSummary = new StringBuilder();
      int shownItems = 0;
      for (var item : sale.path("items")) {
        String text = "；" + item.path("name").asText() + " [" + item.path("sku").asText()
            + "] × " + item.path("quantity").asText();
        if (itemSummary.length() + text.length() > itemBudget) break;
        itemSummary.append(text);
        shownItems++;
      }
      note.append(itemSummary);
      if (shownItems < sale.path("items").size()) note.append(omittedItems);
    }
    if (shown < sales.size()) note.append("\n以上展示 ").append(shown).append(" 张，其余 ").append(sales.size() - shown)
        .append(" 张及完整商品明细请在 CRM 本单的关联单据中查看。");
    if (!order.path("note").asText().isBlank()) note.append("\n补录备注：").append(order.path("note").asText());
    ObjectNode summary = order.deepCopy();
    summary.remove("source");
    summary.put("note", note.toString());
    summary.putArray("items").addObject().put("product", "settlement-summary").put("qty", 1).put("price", total);
    var catalog = mapper.createArrayNode();
    catalog.addObject().put("id", "settlement-summary").put("name", "聚水潭结算补录汇总（" + sales.size() + " 张已发货销售单）")
        .put("jstSku", "不适用（结算汇总）").put("model", "结算汇总，非新增商品");
    var details = mapper.createObjectNode();
    for (String key : List.of("recipientName", "recipientPhone", "recipientAddress")) details.put(key, "不适用（聚水潭已发货结算）");
    details.putArray("discounts").add(0);
    return build(mapper, definition, summary, catalog, details, ownerOpenId, true);
  }

  static boolean requiresOwnerIdentity(ObjectMapper mapper, JsonNode definition) {
    for (var widget : widgets(mapper, definition))
      if ("签单人".equals(widget.path("name").asText().strip()) && "contact".equals(widget.path("type").asText())) return true;
    return usesDedicatedPrepaymentForm(mapper, definition);
  }

  static boolean recipientRequired(ObjectMapper mapper, JsonNode definition) {
    for (var widget : widgets(mapper, definition)) {
      String key = FIELDS.get(widget.path("name").asText().strip());
      if (key != null && key.startsWith("recipient") && widget.path("required").asBoolean()) return true;
    }
    return false;
  }

  static boolean discountRequired(ObjectMapper mapper, JsonNode definition) {
    for (var widget : widgets(mapper, definition)) {
      if (!"items".equals(FIELDS.get(widget.path("name").asText().strip()))) continue;
      for (var child : widget.path("children"))
        if ("discount".equals(LINE_FIELDS.get(child.path("name").asText().strip())) && child.path("required").asBoolean()) return true;
    }
    return false;
  }

  static List<String> prepaymentCategories(ObjectMapper mapper, JsonNode definition) {
    var result = new java.util.ArrayList<String>();
    for (var widget : widgets(mapper, definition))
      if ("收款类别".equals(widget.path("name").asText().strip()))
        for (var option : widget.path("option"))
          if (!option.path("text").asText().isBlank()) result.add(option.path("text").asText());
    return result;
  }

  private static JsonNode widgets(ObjectMapper mapper, JsonNode definition) {
    JsonNode form = definition.path("form");
    if (form.isTextual()) {
      try { form = mapper.readTree(form.asText()); }
      catch (Exception failure) { throw new ApiException(422, "飞书审批模板表单格式无效"); }
    }
    require(form.isArray(), "飞书审批模板表单格式无效");
    return form;
  }

  private static void validateId(JsonNode widget, Set<String> seen) {
    require(!widget.path("id").asText().isBlank() && seen.add(widget.path("id").asText()), "飞书审批模板字段编号缺失或重复");
  }

  private static void requireOptional(JsonNode widget) {
    if (widget.path("required").asBoolean() && !"text".equals(widget.path("type").asText()))
      throw new ApiException(422, "飞书审批模板存在未填写或尚未支持的必填字段：" + widget.path("name").asText());
  }

  private static void requireType(JsonNode widget, String... allowed) {
    require(List.of(allowed).contains(widget.path("type").asText()), "飞书审批模板字段类型不匹配：" + widget.path("name").asText());
  }

  private static ObjectNode value(ArrayNode form, JsonNode widget) {
    return form.addObject().put("id", widget.path("id").asText()).put("type", widget.path("type").asText());
  }

  private static void writeText(ArrayNode form, JsonNode widget, String text) {
    requireType(widget, "input", "textarea");
    require(text.length() <= 5000 && (!text.isBlank() || !widget.path("required").asBoolean()), "请填写" + widget.path("name").asText());
    value(form, widget).put("value", text);
  }

  private static void writeNumber(ArrayNode form, JsonNode widget, BigDecimal number) {
    requireType(widget, "amount", "number");
    var field = value(form, widget).put("value", number);
    if ("amount".equals(widget.path("type").asText())) {
      boolean cny = false;
      for (var currency : widget.path("option").path("currencyRange")) cny |= "CNY".equals(currency.asText());
      require(cny, "飞书审批模板的金额字段须启用人民币");
      field.put("currency", "CNY");
    }
  }

  private static BigDecimal decimal(JsonNode value, String label, BigDecimal max, int scale) {
    require((value.isNumber() || value.isTextual()) && value.asText().length() <= 64, "请填写有效的" + label);
    try {
      var number = new BigDecimal(value.asText()).stripTrailingZeros();
      require(number.signum() >= 0 && number.scale() <= scale && number.compareTo(max) <= 0, "请填写有效的" + label);
      return number.scale() < 0 ? number.setScale(0) : number;
    } catch (NumberFormatException failure) { throw new ApiException("请填写有效的" + label); }
  }
}
