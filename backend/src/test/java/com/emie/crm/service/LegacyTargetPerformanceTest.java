package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LegacyTargetPerformanceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final CrmRepository db = mock(CrmRepository.class);
  private final ObjectNode state = mapper.createObjectNode();
  private final List<Map<String, Object>> archive = new ArrayList<>();
  private final List<Map<String, Object>> scopeRows = new ArrayList<>(), accounts = new ArrayList<>(), departments = new ArrayList<>();
  private final BigDecimal current = new BigDecimal("4739183.40");

  @BeforeEach void setup() {
    state.putArray("orders");
    addCutoff("legacy-feishu-crm", "2026-12-09");
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree((String)call.getArgument(0)));
    when(db.rows(anyString(), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (sql.equals(LegacyTargetPerformance.ARCHIVE_SELECT)) return archive;
      if (sql.equals(SalesTargetScopeService.SELECT)) return scopeRows;
      if (sql.equals(SalesTargetScopeService.ACCOUNTS)) return accounts;
      if (sql.contains("FROM departments")) return departments;
      return List.of();
    });
  }

  private void addCutoff(String system, String cutoff) {
    ((com.fasterxml.jackson.databind.node.ArrayNode)state.path("orders")).addObject()
        .putObject("legacySource").put("system", system).put("cutoffDate", cutoff);
  }

  private ObjectNode values(String date, String owner, String achieved) {
    return mapper.createObjectNode().put("日期", date).put("销售人员", owner).put("已完成（订单）", achieved);
  }

  private void archive(ObjectNode values) {
    var payload = mapper.createObjectNode(); payload.set("values", values);
    archive.add(Map.of("record_id", "source-" + archive.size(), "payload", payload.toString()));
  }

  private LegacyTargetPerformance.Result resolve(String month) {
    return LegacyTargetPerformance.resolve(db, state, YearMonth.parse(month), new SalesTargetScopeService(db).snapshot()::includes, current);
  }

  private void assertCurrent(String month) {
    var result = resolve(month);
    assertEquals(current, result.achievedAmount()); assertEquals("current-business", result.performanceBasis());
    assertNull(result.historicalAsOf());
  }

  @Test void endedMonthUsesExactSourceAggregateAndRetainsCutoffProvenance() {
    archive(values("2026-11-01T09:01:12", "蔡小露", "¥552,160.00"));
    archive(values("2026-11-01", "其他历史人员", "￥1,502,066.16"));
    var result = resolve("2026-11");
    assertEquals(new BigDecimal("2054226.16"), result.achievedAmount());
    assertEquals("legacy-monthly", result.performanceBasis()); assertEquals("2026-12-09", result.historicalAsOf());
    verify(db, never()).state(any(com.fasterxml.jackson.databind.JsonNode.class)); verify(db, never()).jdbc();
  }

  @Test void explicitZeroIsHistoricalAndPrecisionIsRoundedOnlyAfterSumming() {
    archive(values("2026-11-01", "甲", "¥0.00"));
    assertEquals(new BigDecimal("0.00"), resolve("2026-11").achievedAmount());
    assertEquals("legacy-monthly", resolve("2026-11").performanceBasis());
    archive.clear();
    archive(values("2026-11-01", "甲", "0.004")); archive(values("2026-11-01", "乙", "0.004"));
    assertEquals(new BigDecimal("0.01"), resolve("2026-11").achievedAmount());
  }

  @Test void currentMonthFutureMonthAndMissingArchiveKeepCurrentBusiness() {
    archive(values("2026-12-01", "甲", "622613"));
    assertCurrent("2026-12"); assertCurrent("2027-01");
    verify(db, never()).rows(eq(LegacyTargetPerformance.ARCHIVE_SELECT), any(Object[].class));
    assertCurrent("2026-11");
  }

  @Test void cutoffRequiresImportedSourceAndUsesTheEarliestValidMonth() {
    state.withArray("orders").removeAll();
    addCutoff("ordinary-crm", "2026-12-09");
    addCutoff("legacy-feishu-crm", "not-a-date");
    archive(values("2026-11-01", "甲", "123"));
    assertCurrent("2026-11");
    addCutoff("legacy-feishu-crm", "2026-12-09");
    assertEquals("legacy-monthly", resolve("2026-11").performanceBasis());
    addCutoff("legacy-feishu-crm", "2026-11-15");
    assertCurrent("2026-11");
    archive(values("2026-10-01", "甲", "12"));
    assertEquals("2026-11-15", resolve("2026-10").historicalAsOf());
  }

  @Test void archivedAmountsFollowTheEligibleRosterEvenWhenTheArchivedGoalDiffers() {
    archive(values("2026-02-01", "赖俊宇", "6,006.90").putNull("本月目标"));
    archive(values("2026-02-01", "钟武鹏", "15,958.00").put("本月目标", "20000"));
    var result = LegacyTargetPerformance.resolve(db, state, YearMonth.of(2026, 2), "赖俊宇"::equals, current);
    assertEquals(new BigDecimal("6006.90"), result.achievedAmount());
  }

  @Test void selectedDepartmentScopeAppliesWithoutGuessingHistoricalIdentity() {
    departments.add(Map.of("id", "d1", "name", "一部"));
    accounts.add(Map.of("owner", "已匹配", "departmentId", "d1", "department", "一部"));
    scopeRows.add(Map.of("mode", "selected", "department_ids", "[\"d1\"]", "revision", 1L));
    archive(values("2026-11-01", "已匹配", "20"));
    archive(values("2026-11-01", "未匹配历史人员", "80"));
    assertEquals(new BigDecimal("20.00"), resolve("2026-11").achievedAmount());
    scopeRows.clear(); scopeRows.add(Map.of("mode", "selected", "department_ids", "[]", "revision", 2L));
    assertEquals(new BigDecimal("0.00"), resolve("2026-11").achievedAmount());
    assertEquals("legacy-monthly", resolve("2026-11").performanceBasis());
  }

  @Test void invalidOrMissingSelectedMonthAmountsAreUnknownRatherThanZeroOrCurrentSales() {
    for (String invalid : List.of("", "—", "¥1,2.00", "NaN", "not money")) {
      archive.clear(); archive(values("2026-11-01", "甲", invalid));
      var result = resolve("2026-11");
      assertNull(result.achievedAmount(), invalid); assertEquals("legacy-unavailable", result.performanceBasis());
    }
    archive.clear(); var missing = values("2026-11-01", "甲", "1"); missing.remove("已完成（订单）"); archive(missing);
    assertNull(resolve("2026-11").achievedAmount());
    archive.clear(); archive(values("2026-11-01", "", "100"));
    assertNull(resolve("2026-11").achievedAmount());
  }

  @Test void undatedRowsDoNotInventAMonthOrInvalidateAnotherMonthsValidArchive() {
    archive(values(null, "无日期历史行", "0"));
    assertCurrent("2026-11");
    archive(values("2026-10-invalid", "别月坏日期", "not money"));
    archive(values("2026-11-01", "甲", "10"));
    assertEquals(new BigDecimal("10.00"), resolve("2026-11").achievedAmount());
    archive(values("2026-11-31", "本月坏日期", "20"));
    assertEquals("legacy-unavailable", resolve("2026-11").performanceBasis());
    assertNull(resolve("2026-11").achievedAmount());
  }

  @Test void sourceDateWithOffsetUsesShanghaiMonthAndNumericAmountsStayExact() {
    var value = values("2026-10-31T16:00:00Z", "甲", "unused");
    value.put("已完成（订单）", new BigDecimal("11.23")); archive(value);
    assertEquals(new BigDecimal("11.23"), resolve("2026-11").achievedAmount());
  }

  @Test void unknownNonemptyDatesAndMalformedArchiveStructuresAreUnavailable() {
    for (String payload : List.of("{bad JSON", "null", "{}", "{\"values\":[]}", "{\"values\":null}")) {
      archive.clear(); archive.add(Map.of("record_id", "corrupt", "payload", payload));
      var result = resolve("2026-11");
      assertEquals("legacy-unavailable", result.performanceBasis(), payload);
      assertNull(result.achievedAmount(), payload);
    }
    archive.clear(); archive(values("unknown-date", "甲", "100"));
    assertEquals("legacy-unavailable", resolve("2026-11").performanceBasis());
    assertNull(resolve("2026-11").achievedAmount());
  }

  @Test void jsonNumberParsingDoesNotPassThroughBinaryFloatingPoint() {
    archive.add(Map.of("record_id", "precise", "payload", """
        {"values":{"日期":"2026-11-01","销售人员":"甲","已完成（订单）":9007199254740993.01}}
        """));
    assertEquals(new BigDecimal("9007199254740993.01"), resolve("2026-11").achievedAmount());
  }

  @Test void databaseFailuresAreNotMistakenForAbsentHistoricalRecords() {
    when(db.rows(eq(LegacyTargetPerformance.ARCHIVE_SELECT), any(Object[].class)))
        .thenThrow(new IllegalStateException("database offline"));
    assertEquals("database offline", assertThrows(IllegalStateException.class, () -> resolve("2026-11")).getMessage());
  }
}
