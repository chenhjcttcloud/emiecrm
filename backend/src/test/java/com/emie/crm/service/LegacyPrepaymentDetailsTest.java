package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;

class LegacyPrepaymentDetailsTest {
  private final CrmRepository db = spy(new CrmRepository(null, new ObjectMapper()));
  private final Actor reader = new Actor("staff", "销售", Set.of("business.read"), false,
      new ShopScope("sandbox", Set.of("81")));
  private final String note = "   核对\r\n产品 原文 $1 🧾\t ";
  private final ObjectNode source = db.object().put("recordId","321").put("status","已批准")
      .put("orderNumber","OLD").put("archiveId","a").put("note",note).put("total",2200);

  private void prepare(String archiveId) {
    source.putObject("originalRecord").put("token","not for display");
    source.putArray("items").addObject().putNull("name").put("total",0).put("cost",120);
    source.putArray("attachments").addObject().put("name","a.png").put("fileId","private")
        .put("type","image/png").put("size",3).put("sha256","checksum");
    var entry = new HashMap<String,Object>();
    entry.put("record_id","321");
    entry.put("order_number","OLD");
    entry.put("archive_id", archiveId);
    entry.put("payload",db.encode(source));
    doReturn(List.of(entry)).when(db).rows(contains("FROM legacy_prepayment_sources"));
  }

  @Test void theVisibleArchiveMustMatchBothIdentitiesAndExposeOnlyTheProjection() {
    prepare("a");
    var record = db.object().put("id",LegacyPrepayments.PREFIX+"a").put("orderNumber","different");
    var visible=List.of(record);
    LegacyPrepaymentDetails.attach(db,db.object(),reader,visible);
    assertFalse(record.has("note"));
    record.put("orderNumber","OLD");
    LegacyPrepaymentDetails.attach(db,db.object(),reader,visible);
    assertEquals(note,record.path("note").textValue());
    assertFalse(record.has("originalRecord"));
    assertFalse(record.at("/items/0").has("cost"));
    assertTrue(record.at("/items/0/name").isNull());
    assertEquals(0,record.at("/items/0/total").intValue());
    assertFalse(record.at("/attachments/0").has("fileId"));
    assertEquals("/api/legacy/history/prepayments/files/321/1",record.at("/attachments/0/url").textValue());
    byte[] file={1,2,3};
    doReturn(List.of(Map.of("content",file))).when(db).rows(contains("FROM legacy_prepayment_files"),
        eq("321"),eq(1),eq(3L),eq("checksum"));
    assertArrayEquals(file,LegacyPrepaymentDetails.image(db,visible,"321",1).content());
    assertEquals(404,assertThrows(ApiException.class,()->LegacyPrepaymentDetails.image(db,List.of(),"321",1)).status());
    assertThrows(ApiException.class,()->LegacyPrepaymentDetails.image(db,visible,"321",2));
    assertThrows(ApiException.class,()->LegacyPrepaymentDetails.image(db,visible,"322",1));
  }

  @Test void supplementNeverRevealsAHiddenDeletedOrAmbiguousOrder() {
    source.put("archiveId","");
    prepare(null);
    var state=db.object();
    var order=state.putArray("orders").addObject().put("id","live").put("type","预收款订单").put("total",0);
    order.putObject("legacySource").put("system","legacy-feishu-crm").put("appRecordId","321");
    order.putArray("previousOrderNumbers").add("OLD");
    var visible = new ArrayList<ObjectNode>();
    LegacyPrepaymentDetails.attach(db,state,reader,visible);
    assertTrue(visible.isEmpty());
    order.put("accessShopId","81");
    LegacyPrepaymentDetails.attach(db,state,reader,visible);
    assertEquals(2200,visible.getFirst().path("total").intValue());
    assertEquals("live",visible.getFirst().path("nativeOrderId").textValue());
    assertEquals(0,order.path("total").intValue());
    assertFalse(order.has("attachments"));
    visible.clear();
    order.put("deletedAt","yesterday");
    LegacyPrepaymentDetails.attach(db,state,reader,visible);
    assertTrue(visible.isEmpty());
    order.remove("deletedAt");
    state.withArray("orders").add(order.deepCopy().put("id","other"));
    LegacyPrepaymentDetails.attach(db,state,reader,visible);
    assertTrue(visible.isEmpty());
    var denied = new Actor("other","访客",Set.of());
    assertEquals(403,assertThrows(ApiException.class,
        ()->new LegacyHistoryService(db).prepaymentFile(denied,"321",1)).status());
  }
}
