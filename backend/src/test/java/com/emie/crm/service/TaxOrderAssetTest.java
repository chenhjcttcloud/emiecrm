package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class TaxOrderAssetTest {
  private static final Actor domestic = new Actor("admin", "管理员", Set.of("business.read"));
  private static final Actor overseas = new Actor("sales", "销售", Set.of("business.read"), true);
  private static final String id = "a".repeat(64);
  private static final String url = AssetService.PREFIX + id;
  private final ObjectMapper mapper = new ObjectMapper();
  private final CrmRepository db = mock(CrmRepository.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final AssetService assets = new AssetService(db);
  private final ObjectNode state = mapper.createObjectNode().put("revision", 1);

  private ObjectNode order(boolean tax) {
    var order = state.withArray("orders").addObject().put("taxDeclaration", tax);
    order.putArray("attachments").addObject().put("url", url);
    return order;
  }

  @BeforeEach void setup() {
    when(db.jdbc()).thenReturn(jdbc);
    when(db.state(false)).thenReturn(state);
    when(jdbc.queryForObject("SELECT revision_value FROM state WHERE id=1", String.class))
        .thenAnswer(call -> state.path("revision").asText());
    when(jdbc.queryForList("SELECT content_type,content FROM assets WHERE id=?", id))
        .thenReturn(List.of(Map.of("content_type", "image/png", "content", new byte[]{1})));
  }

  @Test void deniesDirectAndRelinkedPrivateImagesButAllowsOverseasAndInternalBackup() {
    var attachments = order(true).path("attachments");
    assertEquals(404, assertThrows(ApiException.class, () -> assets.read(id, domestic)).status());
    assertThrows(ApiException.class, () -> assets.requireVisibleAttachments(attachments, domestic, state));
    verify(jdbc, never()).queryForList("SELECT content_type,content FROM assets WHERE id=?", id);
    assertDoesNotThrow(() -> assets.requireVisibleAttachments(attachments, overseas));
    assertEquals("image/png", assets.read(id, overseas).contentType());
    assertTrue(assets.backup(state).containsKey(id));
  }

  @Test void unlinkedUploadsAndSharedReferencesStayVisibleAcrossRevisions() {
    assertNotNull(assets.read(id, domestic));
    assertNotNull(assets.read(id, domestic));
    verify(db, times(1)).state(false);
    order(true); state.put("revision", 2);
    assertThrows(ApiException.class, () -> assets.read(id, domestic));
    order(false); state.put("revision", 3);
    assertNotNull(assets.read(id, domestic));
    state.withArray("orders").remove(1);
    state.putArray("products").addObject().put("image", url);
    state.put("revision", 4);
    assertNotNull(assets.read(id, domestic));
  }

  @Test void pendingReceiptMayShareAnImageWithoutChangingTheBusinessRevision() {
    order(true);
    assertThrows(ApiException.class, () -> assets.read(id, domestic));
    when(db.rows(contains("feishu_receipt_approvals"), eq(url), eq(url), eq(url), eq(url)))
        .thenReturn(List.of(Map.of("1", 1)));
    assertNotNull(assets.read(id, domestic));
    verify(db, times(1)).state(false);
  }

  @Test void protectsImagesInPreviousTaxApprovalSnapshotsAndChecksBeforeRelinking() {
    var snapshots = mapper.createArrayNode().add(order(true).deepCopy());
    state.withArray("orders").removeAll();
    when(db.rows(contains("FROM feishu_order_approvals"))).thenReturn(List.of(Map.of("snapshots", snapshots.toString())));
    when(db.parse(snapshots.toString())).thenReturn(snapshots);
    assertThrows(ApiException.class, () -> assets.requireVisibleAttachments(snapshots.get(0).path("attachments"), domestic, state));
    verify(db, never()).state(false);
    assertThrows(ApiException.class, () -> assets.read(id, domestic));
  }
}
