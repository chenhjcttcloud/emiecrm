package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class OrderEditorServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();

  @Test void canonicalTokensPreserveArraysAndIdentifiersButCompareSchemaMoneyExactly() throws Exception {
    assertEquals(OrderEditorService.token(mapper.readTree("{\"price\":1.0,\"id\":\"001\",\"items\":[1,2]}")),
        OrderEditorService.token(mapper.readTree("{\"items\":[1.00,2],\"id\":\"001\",\"price\":\"1.000000\"}")));
    assertNotEquals(OrderEditorService.token(mapper.readTree("{\"id\":\"001\"}")), OrderEditorService.token(mapper.readTree("{\"id\":\"1\"}")));
    assertNotEquals(OrderEditorService.token(mapper.readTree("[1,2]")), OrderEditorService.token(mapper.readTree("[2,1]")));
    assertNotEquals(OrderEditorService.token(mapper.readTree("{\"qty\":\"bad\"}")), OrderEditorService.token(mapper.readTree("{\"qty\":0}")));
  }

  @Test void preconditionsAreNotPartOfTheDurableBusinessCommandIdentity() throws Exception {
    var input = mapper.createObjectNode(); input.putObject("order").put("id", "o1").put("total", "1.00");
    String before = OrderEditorService.commandHash("draft", "o1", input);
    input.put("baseOrderEtag", "changed").putObject("references").put("changed", true);
    assertEquals(before, OrderEditorService.commandHash("draft", "o1", input));
    input.withObject("order").put("note", "different");
    assertNotEquals(before, OrderEditorService.commandHash("draft", "o1", input));
    assertNotEquals(before, OrderEditorService.commandHash("submit", "o1", input));
  }

  @Test void wholeDocumentInputsFailBeforeAnyDatabaseRead() {
    var db = mock(CrmRepository.class);
    var editor = new OrderEditorService(db, mock(BusinessService.class), mock(FeishuSalesApprovalService.class),
        mock(JushuitanService.class), mock(PlatformTransactionManager.class));
    var actor = new Actor("sales", "销售", Set.of("business.read", "business.write"));
    var body = mapper.createObjectNode().put("requestId", "editor-request-0001");
    body.putObject("order").put("id", "o1"); body.putNull("baseOrderEtag"); body.putObject("data").putArray("orders");
    assertEquals(400, assertThrows(ApiException.class, () -> editor.draft("o1", body, actor)).status());
    verifyNoInteractions(db);
    body.remove("data"); body.withObject("order").putArray("orders");
    assertEquals(400, assertThrows(ApiException.class, () -> editor.draft("o1", body, actor)).status());
    verifyNoInteractions(db);
  }
}
