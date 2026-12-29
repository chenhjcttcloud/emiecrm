package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class RetailSyncServiceTest {
  private final ObjectMapper json = new ObjectMapper();
  private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T03:00:00Z"), ZoneOffset.UTC);
  private final ObjectNode job = json.createObjectNode();

  private void done() {
    String end = RetailSyncService.parameters("15", job).get("modified_end").toString();
    RetailSyncService.advance(job, json.createObjectNode().put("has_next", false), end, 0, clock);
  }

  @Test void thirtyLocalCalendarDaysInSevenDaySlicesWithSeparateArchivePages() {
    RetailSyncService.prepare(job, 1, clock);
    var first = RetailSyncService.parameters("15", job);
    assertEquals("2026-11-16 00:00:00", first.get("modified_begin"));
    assertEquals("2026-11-22 23:59:59", first.get("modified_end"));
    assertEquals(15L, first.get("shop_id"));
    assertEquals(false, first.get("archive"));
    assertEquals(50, first.get("page_size"));
    assertFalse(first.containsKey("status"));
    assertFalse(first.containsKey("is_offline_shop"));
    assertEquals(true, RetailSyncService.parameters("0", job).get("is_offline_shop"));
    done();
    var archive = RetailSyncService.parameters("15", job);
    assertEquals(true, archive.get("archive"));
    assertEquals(first.get("modified_end"), archive.get("modified_end"));
    done();
    assertEquals("2026-11-23 00:00:00", RetailSyncService.parameters("15", job).get("modified_begin"));
    for (int i = 0; i < 7; i++) done();
    assertEquals("RUNNING", job.path("status").asText());
    assertFalse(job.has("watermark"));
    done();
    assertEquals("COMPLETE", job.path("status").asText());
    assertEquals("2026-12-15 11:00:00", job.path("watermark").asText());
    assertEquals(clock.instant().toString(), job.path("lastSuccessAt").asText());
  }

  @Test void activeWindowReusesItsCutoffAfterRestartOrFailure() {
    RetailSyncService.prepare(job, 1, clock);
    RetailSyncService.advance(job, json.createObjectNode().put("has_next", true).put("data_count", 55),
        "2026-11-22 23:59:59", 50, clock);
    var page = RetailSyncService.parameters("15", job);
    job.put("status","FAILED").put("error","timeout");
    RetailSyncService.prepare(job, 1, Clock.offset(clock, Duration.ofHours(6)));
    assertEquals(page, RetailSyncService.parameters("15", job));
    assertEquals(2, page.get("page_index"));
    assertEquals(50, job.path("processed").asLong());
    assertFalse(job.has("error"));
    assertEquals("2026-12-15 11:00:00", job.path("until").asText());
  }

  @Test void incrementalOverlapIsExtendedAcrossMidnightWithoutSkippingAnOutage() {
    job.put("watermark","2026-12-15 10:45:00").put("status","COMPLETE");
    RetailSyncService.prepare(job, 1, clock);
    assertEquals("2026-12-15 10:30:00", job.path("from").asText());
    job.put("watermark","2026-12-14 23:45:00").put("status","COMPLETE");
    RetailSyncService.prepare(job, 1, clock);
    assertEquals("2026-12-14 00:00:00", job.path("from").asText());
    job.put("watermark","2026-10-28 11:00:00").put("claim","old");
    RetailSyncService.prepare(job, 2, clock);
    assertEquals("2026-10-28 10:45:00", job.path("from").asText());
    assertFalse(job.has("claim"));
  }

  @Test void rejectsWrongPagesMissingFinalityAndIncompleteCounts() throws Exception {
    RetailSyncService.prepare(job, 1, clock);
    for (var invalid : new String[]{
        "{\"code\":190}",
        "{\"code\":0,\"data\":{\"orders\":[]}}",
        "{\"code\":0,\"data\":{\"orders\":null,\"has_next\":false}}",
        "{\"code\":0,\"data\":{\"orders\":[],\"has_next\":true}}",
        "{\"code\":0,\"data\":{\"orders\":[],\"has_next\":false,\"page_index\":2}}",
        "{\"code\":0,\"data\":{\"orders\":[{}],\"has_next\":false,\"data_count\":5}}"}) {
      assertThrows(RuntimeException.class, () -> RetailSyncService.validatedPage(json.readTree(invalid), job));
    }
    for (var empty : new String[]{"[]", "null"}) {
      var response = json.readTree("{\"code\":0,\"data\":{\"orders\":" + empty
          + ",\"data_count\":0,\"has_next\":false,\"page_index\":1}}");
      var page = RetailSyncService.validatedPage(response, job);
      assertTrue(page.isArray() && page.isEmpty());
    }
  }

  @Test void unavailableGatewayCannotQueueAndPublicStatusHidesClaims() {
    var client = mock(JushuitanClient.class);
    var service = new RetailSyncService(new CrmRepository(null, json), client, null,
        mock(PlatformTransactionManager.class), "sandbox");
    service.tick();
    assertThrows(ApiException.class, () -> service.request("15"));
    verify(client, never()).query(anyString(),any());
    assertEquals("IDLE", service.status(null).path("status").asText());
    var safe = service.status(job.put("claim","secret").put("revision",3).put("status","RUNNING"));
    assertEquals("RUNNING", safe.path("status").asText());
    assertFalse(safe.has("claim"));
    assertFalse(safe.has("revision"));
  }
}
