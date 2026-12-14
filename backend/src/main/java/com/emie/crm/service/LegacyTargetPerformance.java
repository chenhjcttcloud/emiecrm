package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeParseException;

/** Historical goal-card projection only; it never replaces current sales or financial records. */
final class LegacyTargetPerformance {
  static final String ARCHIVE_SELECT =
      "SELECT record_id,payload FROM legacy_history_records WHERE table_name=? ORDER BY record_id";
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final ObjectMapper ARCHIVE_JSON = new ObjectMapper()
      .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

  record Result(BigDecimal achievedAmount, String performanceBasis, String historicalAsOf) {}

  private LegacyTargetPerformance() {}

  static Result resolve(CrmRepository db, JsonNode state, YearMonth selectedMonth,
                        SalesTargetScopeService.Snapshot scope, BigDecimal currentOrderAmount) {
    LocalDate cutoff = cutoff(state);
    if (cutoff == null || !selectedMonth.isBefore(YearMonth.from(cutoff)))
      return current(currentOrderAmount);

    boolean sourceMonthPresent = false, invalid = false;
    BigDecimal achieved = BigDecimal.ZERO;
    for (var row : db.rows(ARCHIVE_SELECT, "销售业绩目标")) {
      JsonNode values;
      try {
        JsonNode payload = ARCHIVE_JSON.readTree(java.util.Objects.toString(row.get("payload"), ""));
        values = payload == null ? null : payload.path("values");
      } catch (JsonProcessingException malformed) {
        // An unassignable corrupt archive cannot safely establish any closed-month total.
        sourceMonthPresent = true; invalid = true; continue;
      }
      if (values == null || !values.isObject()) {
        sourceMonthPresent = true; invalid = true; continue;
      }
      JsonNode dateNode = values.path("日期");
      String rawDate = dateNode.isMissingNode() || dateNode.isNull() ? ""
          : dateNode.isTextual() ? dateNode.asText().strip() : "invalid-date-type";
      LocalDate day = sourceDate(rawDate);
      if (day == null) {
        // Undated source rows have no month. A malformed date that does identify this
        // month cannot masquerade as a complete zero-valued historical aggregate.
        if (!rawDate.isEmpty() && !identifiesAnotherMonth(rawDate, selectedMonth)) {
          sourceMonthPresent = true;
          invalid = true;
        }
        continue;
      }
      if (!YearMonth.from(day).equals(selectedMonth)) continue;
      sourceMonthPresent = true;
      JsonNode ownerNode = values.path("销售人员");
      String owner = ownerNode.isTextual() ? ownerNode.asText().strip() : "";
      if (owner.isEmpty()) { invalid = true; continue; }
      if (!scope.includes(owner)) continue;
      BigDecimal value = sourceAmount(values.path("已完成（订单）"));
      if (value == null) invalid = true;
      else achieved = achieved.add(value);
      // A blank 本月目标 still contributes to the source card's SUM(已完成（订单）).
    }
    if (!sourceMonthPresent) return current(currentOrderAmount);
    if (invalid) return new Result(null, "legacy-unavailable", cutoff.toString());
    return new Result(achieved.setScale(2, RoundingMode.HALF_UP), "legacy-monthly", cutoff.toString());
  }

  private static Result current(BigDecimal currentOrderAmount) {
    return new Result(currentOrderAmount, "current-business", null);
  }

  private static LocalDate cutoff(JsonNode state) {
    LocalDate earliest = null;
    for (var order : state.path("orders")) {
      if (!LegacyHistoryViews.historical(order)) continue;
      try {
        LocalDate candidate = LocalDate.parse(order.path("legacySource").path("cutoffDate").asText());
        if (earliest == null || candidate.isBefore(earliest)) earliest = candidate;
      } catch (DateTimeParseException ignored) { }
    }
    return earliest;
  }

  private static LocalDate sourceDate(String value) {
    try { return OffsetDateTime.parse(value).atZoneSameInstant(SHANGHAI).toLocalDate(); }
    catch (DateTimeParseException ignored) { }
    try { return LocalDateTime.parse(value.replace(' ', 'T')).toLocalDate(); }
    catch (DateTimeParseException ignored) { }
    try { return LocalDate.parse(value); }
    catch (DateTimeParseException ignored) { return null; }
  }

  private static boolean identifiesAnotherMonth(String value, YearMonth selectedMonth) {
    if (value.length() < 7) return false;
    try { return !YearMonth.parse(value.substring(0, 7)).equals(selectedMonth); }
    catch (DateTimeParseException ignored) { return false; }
  }

  private static BigDecimal sourceAmount(JsonNode node) {
    if (node.isNumber()) return node.decimalValue();
    if (!node.isTextual()) return null;
    String value = node.asText().strip();
    if (value.startsWith("¥") || value.startsWith("￥")) value = value.substring(1).strip();
    if (value.length() > 80 || !value.matches("-?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]+)?")) return null;
    return new BigDecimal(value.replace(",", ""));
  }
}
