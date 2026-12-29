package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

/** Builds only from the authorized order/report snapshot. No data is fetched while writing cells. */
final class OrderWorkbook implements AutoCloseable {
  private final SXSSFWorkbook book = new SXSSFWorkbook(100);
  private final CellStyle header = book.createCellStyle();
  private final CellStyle money = numeric("#,##0.00");
  private final CellStyle price = numeric("#,##0.00########");
  private final CellStyle quantity = numeric("#,##0.######");
  private final CellStyle wholeQuantity = numeric("#,##0");
  private final Map<Sheet, Integer> columnCounts = new LinkedHashMap<>();
  private final Sheet summary, details;
  private final boolean costs;

  private OrderWorkbook(boolean withSummary, boolean withDetails, boolean costs) {
    this.costs = costs;
    book.setCompressTempFiles(true);
    var font = book.createFont();
    font.setBold(true);
    font.setColor(IndexedColors.WHITE.getIndex());
    header.setFont(font);
    header.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
    header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
    header.setVerticalAlignment(VerticalAlignment.CENTER);
    var columns = new ArrayList<>(List.of("订单编号","客户名称","签单人","订单类型","审批状态","归属日期",
        "商品名称","SKU","产品代码","规格型号","条码","上市时间","数量","销售单价","销售小计","聚水潭单号","发货日期"));
    if (withSummary) columns.addAll(List.of("回款状态","收款方式","订单总额（首行）","已收金额（首行）","待收金额（首行）","运费（首行）"));
    if (costs) columns.addAll(List.of("历史成本单价","历史成本小计","历史毛利"));
    details = withDetails ? sheet("订单明细", columns) : null;
    var fields = new ArrayList<>(List.of("订单编号","客户名称","签单人","订单类型","审批状态","创建时间","更新时间",
        "订单总额","运费","已收金额","待收金额","回款状态","收款方式","订单备注"));
    if (withDetails) fields.addAll(List.of("导出商品行数","明细说明"));
    summary = withSummary ? sheet("订单汇总", fields) : null;
  }

  static byte[] orders(List<JsonNode> orders, Map<String, JsonNode> shipments, Map<String, JsonNode> products,
                       Map<String, ? extends JsonNode> linked, boolean details) {
    try (var file = new OrderWorkbook(true, details, false)) {
      for (var order : orders) {
        String id = order.path("id").asText();
        var shipment = shipments.get(id);
        var effective = shipment == null ? order : shipment.path("effectiveOrder");
        var warnings = new LinkedHashSet<String>();
        List<Map<String, Object>> lines = details
            ? SalesService.productRows(order, shipment, effective, linked.get(id), products, false, warnings)
            : List.of();
        if (!lines.isEmpty()) {
          var day = SalesService.orderDate(order, warnings);
          for (var line : lines) line.put("date", day);
        }
        file.write(order, shipment, lines, String.join(" ", warnings));
      }
      return file.bytes();
    } catch (IOException error) { throw new ApiException("生成订单 Excel 失败，请稍后重试"); }
  }

  static byte[] items(List<Map<String, Object>> lines, Map<String, JsonNode> orders, Map<String, JsonNode> shipments,
                      boolean includeOrders, boolean costs) {
    try (var file = new OrderWorkbook(includeOrders, true, costs)) {
      var groups = new LinkedHashMap<String, List<Map<String, Object>>>();
      for (var line : lines) groups.computeIfAbsent((String)line.get("orderId"), key -> new ArrayList<>()).add(line);
      groups.forEach((id, group) -> file.write(orders.get(id), shipments.get(id), group, ""));
      return file.bytes();
    } catch (IOException error) { throw new ApiException("生成产品明细 Excel 失败，请稍后重试"); }
  }

  private void write(JsonNode order, JsonNode shipment, List<Map<String, Object>> lines, String note) {
    String number = OrderNumbers.display(order), customer = order.path("customer").asText("");
    String type = BusinessService.isTaxDeclaration(order) ? "海外退税订单" : order.path("type").asText("");
    String owner = order.path("owner").asText(""), status = order.path("status").asText("");
    String created = order.path("created").asText("");
    var data = shipment == null ? order : shipment.path("effectiveOrder");
    BigDecimal total = decimal(data.hasNonNull("total") ? data.get("total") : order.path("total"));
    var paidNode = data.hasNonNull("paid") && !shipmentCredit(shipment) ? data.get("paid") : order.path("paid");
    BigDecimal paid = paidNode.isMissingNode() || paidNode.isNull() ? BigDecimal.ZERO : decimal(paidNode);
    BigDecimal due = total == null || paid == null ? null : total.subtract(paid).max(BigDecimal.ZERO);
    String payment = due == null ? "待核对" : total.signum()==0 ? "无需回款" : due.signum()==0 ? "已回款"
        : paid.signum()>0 ? "部分回款" : "未回款";
    if (BusinessService.isTaxDeclaration(order) || "已取消".equals(status) || "已驳回".equals(status)) {
      payment = BusinessService.isTaxDeclaration(order) ? "海外处理" : status;
      due = BigDecimal.ZERO;
    } else if (LegacyHistoryViews.historical(order) && "已批准".equals(status)) {
      var legacy = order.path("legacySource");
      String original = legacy.path("originalCollectionStatus").asText("");
      if ("已批准".equals(legacy.path("originalAppApprovalStatus").asText()) && legacy.path("workflowCompleted").isBoolean()) {
        if ("未回款".equals(payment)) payment = "待回款";
        if (Set.of("已回款", "待回款", "待批准").contains(original) && equal(total, order.path("total"))
            && equal(paid, order.path("paid")) && equal(paid, legacy.path("paidBaseline"))) {
          boolean conflict = "已回款".equals(original) ? total.compareTo(paid)!=0 : total.compareTo(paid)<=0;
          payment = original + (conflict ? "（历史待核）" : "");
        }
      }
    }
    BigDecimal freight;
    try { freight = DashboardService.salesFreight(order, shipment); }
    catch (IllegalArgumentException invalid) { freight = null; }
    String method = order.path("method").asText("");
    if (summary != null) {
      var row = next(summary);
      strings(row, 0, number, customer, owner, type, status, OrderListService.exportTime(created),
          OrderListService.exportTime(order.path("updated").asText("")));
      number(row, 7, total, money); number(row, 8, freight, money);
      number(row, 9, paid, money); number(row, 10, due, money);
      strings(row, 11, payment, method, order.path("note").asText(""));
      if (details != null) {
        row.createCell(14).setCellValue(lines.size());
        if (!lines.isEmpty() && lines.get(0).get("price")==null) note = "聚水潭结算补录，未记录逐件成交价";
        strings(row, 15, note);
      }
    }
    boolean first = true;
    for (var line : lines) {
      var row = next(details);
      strings(row, 0, number, line.getOrDefault("customer", customer), owner, type, status,
          line.getOrDefault("date", created), line.get("product"), line.getOrDefault("sku", line.get("code")),
          line.get("code"), line.get("model"), line.get("barcode"), line.get("listedOn"));
      var qty = new BigDecimal(line.get("qty").toString());
      number(row, 12, qty, qty.stripTrailingZeros().scale() <= 0 ? wholeQuantity : quantity);
      number(row, 13, line.get("price"), price);
      number(row, 14, line.get("amount"), money);
      strings(row, 15, line.get("soId"), line.get("shippedOn"));
      if (summary != null) {
        strings(row, 17, payment, method);
        if (first) {
          number(row, 19, total, money); number(row, 20, paid, money);
          number(row, 21, due, money); number(row, 22, freight, money);
        }
      }
      if (costs) {
        number(row, 23, line.get("unitCost"), money);
        number(row, 24, line.get("cost"), money); number(row, 25, line.get("profit"), money);
      }
      first = false;
    }
  }

  private static boolean shipmentCredit(JsonNode shipment) {
    return shipment != null && shipment.path("creditFulfillment").asBoolean();
  }

  private static BigDecimal decimal(JsonNode value) {
    try { return new BigDecimal(value.asText()); }
    catch (NumberFormatException error) { return null; }
  }

  private static boolean equal(BigDecimal value, JsonNode other) {
    var amount = decimal(other);
    return value != null && amount != null && amount.compareTo(value)==0;
  }

  private CellStyle numeric(String pattern) {
    var style = book.createCellStyle();
    style.setDataFormat(book.createDataFormat().getFormat(pattern));
    return style;
  }

  private Sheet sheet(String name, List<String> headers) {
    var sheet = book.createSheet(name);
    columnCounts.put(sheet, headers.size());
    sheet.createFreezePane(1, 1);
    var top = sheet.createRow(0);
    top.setHeightInPoints(25);
    for (int i = 0; i < headers.size(); i++) {
      String title = headers.get(i);
      var cell = top.createCell(i);
      cell.setCellStyle(header); cell.setCellValue(title);
      int width = switch (title) {
        case "商品名称", "客户名称", "订单备注", "明细说明" -> 40;
        case "创建时间", "更新时间", "归属日期", "订单编号", "聚水潭单号", "SKU", "产品代码", "条码" -> 27;
        default -> 20;
      };
      sheet.setColumnWidth(i, width * 256);
    }
    return sheet;
  }

  private static Row next(Sheet sheet) {
    int index = sheet.getLastRowNum()+1;
    if (index >= 1048576) throw new ApiException("明细超出 Excel 行数限制，请缩小筛选范围后导出");
    return sheet.createRow(index);
  }

  private static void strings(Row row, int start, Object... values) {
    for (var value : values) {
      if (value != null) {
        String text = value.toString();
        if (text.length()>32767) throw new ApiException("订单字段超过 Excel 单元格长度上限");
        row.createCell(start, CellType.STRING).setCellValue(text);
      }
      start++;
    }
  }

  private static void number(Row row, int index, Object value, CellStyle style) {
    if (value == null) return;
    var n = value instanceof BigDecimal decimal ? decimal : new BigDecimal(value.toString());
    // Excel numeric cells cannot preserve more than 15 significant digits.
    if (n.stripTrailingZeros().precision()>15 || n.stripTrailingZeros().scale()>10) { strings(row,index,n.toPlainString()); return; }
    var cell = row.createCell(index);
    cell.setCellStyle(style);
    cell.setCellValue(n.doubleValue());
  }

  private byte[] bytes() throws IOException {
    columnCounts.forEach((sheet, count) ->
        sheet.setAutoFilter(new CellRangeAddress(0, sheet.getLastRowNum(), 0, count - 1)));
    var buffer = new ByteArrayOutputStream();
    book.write(buffer);
    return buffer.toByteArray();
  }

  @Override public void close() throws IOException { book.close(); }
}
