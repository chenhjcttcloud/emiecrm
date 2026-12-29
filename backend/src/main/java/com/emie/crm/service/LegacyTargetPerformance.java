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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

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
                        Predicate<String> includesOwner, BigDecimal currentOrderAmount) {
    return load(db, state, selectedMonth).resolve(includesOwner, currentOrderAmount);
  }

  // A single archive read supplies the company and both divisions. Bad amounts
  // only affect the rosters that include their owner.
  record Month(LocalDate cutoff, boolean invalid, Map<String, BigDecimal> amounts, Set<String> invalidOwners) {
    static final Month CURRENT = new Month(null, false, Map.of(), Set.of());

    Result resolve(Predicate<String> includesOwner, BigDecimal currentOrderAmount) {
      if (cutoff == null) return current(currentOrderAmount);
      if (invalid || invalidOwners.stream().anyMatch(includesOwner))
        return new Result(null, "legacy-unavailable", cutoff.toString());
      var achieved = amounts.entrySet().stream().filter(e -> includesOwner.test(e.getKey()))
          .map(Map.Entry::getValue).reduce(BigDecimal.ZERO, BigDecimal::add);
      return new Result(achieved.setScale(2, RoundingMode.HALF_UP), "legacy-monthly", cutoff.toString());
    }
  }

  static Month load(CrmRepository db, JsonNode state, YearMonth selectedMonth) {
    LocalDate cutoff = cutoff(state);
    if (cutoff == null || !selectedMonth.isBefore(YearMonth.from(cutoff)))
      return Month.CURRENT;

    boolean sourceMonthPresent = false, invalid = false;
    var amounts = new HashMap<String, BigDecimal>();
    var invalidOwners = new HashSet<String>();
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
      BigDecimal value = sourceAmount(values.path("已完成（订单）"));
      if (owner.isEmpty() || value == null) invalidOwners.add(owner);
      else amounts.merge(owner, value, BigDecimal::add);
    }
    return sourceMonthPresent ? new Month(cutoff, invalid, amounts, invalidOwners) : Month.CURRENT;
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
