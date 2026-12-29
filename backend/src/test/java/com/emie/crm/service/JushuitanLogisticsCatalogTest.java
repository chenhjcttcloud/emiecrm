package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JushuitanLogisticsCatalogTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private JushuitanClient client;
  private JushuitanService service;
  private JsonNode json(String text) throws Exception { return mapper.readTree(text); }
  private ObjectNode request(String code,String name) {
    return mapper.createObjectNode().put("wms_co_id",15136229).put("lc_id",code).put("logistics_company",name);
  }
  @BeforeEach void setup() throws Exception {
    client=mock(JushuitanClient.class);
    service=new JushuitanService(mock(CrmRepository.class),client,mapper,mock(PlatformTransactionManager.class),"sandbox");
    when(client.query(eq("/open/wms/partner/query"),any())).thenReturn(json("{\"code\":0,\"data\":{\"datas\":[{\"wms_co_id\":15136229,\"name\":\"仓库甲\",\"status\":\"生效\"}]}}"));
    when(client.query(eq("/open/logisticscompany/query"),any())).thenReturn(json("""
        {"code":0,"data":{"datas":[{"lc_id":"SF.5","lc_name":"顺丰到付"},{"lc_id":"00012","lc_name":"特殊编码物流"},
        {"lc_id":"ZTZS","lc_name":"自提自送"}],"has_next":false}}
        """));
  }

  @Test void returnsOnlyRealWarehouseConfiguredCompaniesAndPreservesOpaqueCodes() {
    var companies=service.logisticsCatalog(15136229);
    assertEquals(3,companies.size());assertEquals("SF.5",companies.get(0).path("code").asText());
    assertEquals("00012",companies.get(1).path("code").asText());assertEquals("自提自送",companies.get(2).path("name").asText());
    verify(client).query(eq("/open/logisticscompany/query"),eq(Map.of("wms_co_id",15136229L,"page_index",1,"page_size",50)));
    verify(client,never()).query(eq("/open/logistic/query"),any());
  }

  private Map<String, Object> page(long warehouse, int index) {
    return Map.of("wms_co_id",warehouse,"page_index",index,"page_size",50);
  }

  private void branchAndMain() throws Exception {
    when(client.query(eq("/open/wms/partner/query"),any())).thenReturn(json("""
        {"code":0,"data":{"datas":[
          {"co_id":10,"wms_co_id":20,"name":"分仓","is_main":false},
          {"co_id":10,"wms_co_id":10,"name":"主仓","is_main":true},
          {"co_id":30,"wms_co_id":30,"name":"其他公司","is_main":true}
        ]}}
        """));
    when(client.query("/open/logisticscompany/query",page(20,1))).thenReturn(json("""
        {"code":0,"data":{"has_next":false,"datas":[
          {"lc_id":"SF.5","lc_name":"顺丰速运_5"},{"lc_id":"001","lc_name":"分仓专线"},{"lc_id":"SF","lc_name":"顺丰速运"}
        ]}}
        """));
  }

  @Test void sameCompanyMainLabelsPreserveBranchNamesOrderAndExactCodes() throws Exception {
    branchAndMain();
    when(client.query("/open/logisticscompany/query",page(10,1))).thenReturn(json("""
        {"code":0,"data":{"has_next":true,"datas":[
          {"lc_id":"SF","lc_name":"顺丰速运"},{"lc_id":"1","lc_name":"主仓专线"},{"lc_id":"sf.5","lc_name":"其他编码"}
        ]}}
        """));
    when(client.query("/open/logisticscompany/query",page(10,2))).thenReturn(json("""
        {"code":0,"data":{"has_next":false,"datas":[{"lc_id":"SF.5","lc_name":"顺丰到付"}]}}
        """));
    assertEquals(json("""
        [{"code":"SF.5","name":"顺丰速运_5","displayName":"顺丰到付"},
         {"code":"001","name":"分仓专线"},{"code":"SF","name":"顺丰速运"}]
        """),service.logisticsCatalog(20));
    verify(client).query(eq("/open/wms/partner/query"),any());
    verify(client,never()).query("/open/logisticscompany/query",page(30,1));
    assertFalse(service.logisticsCatalog(10).get(0).has("displayName"));
    verify(client,times(2)).query("/open/logisticscompany/query",page(10,1));
  }

  @Test void failedOrIncompleteMainCatalogDoesNotChangeBranchChoices() throws Exception {
    branchAndMain();
    when(client.query("/open/logisticscompany/query",page(10,1))).thenReturn(json("""
        {"code":0,"data":{"has_next":true,"datas":[{"lc_id":"SF.5","lc_name":"顺丰到付"}]}}
        """));
    when(client.query("/open/logisticscompany/query",page(10,2))).thenThrow(new ApiException(503,"查询失败"));
    var rows=service.logisticsCatalog(20);
    assertEquals(3,rows.size());
    assertEquals("顺丰速运_5",rows.get(0).path("name").asText());
    assertFalse(rows.get(0).has("displayName"));
    when(client.query("/open/logisticscompany/query",page(20,1))).thenThrow(new ApiException(503,"分仓不可用"));
    assertThrows(ApiException.class,()->service.logisticsCatalog(20));
    verify(client).query("/open/logisticscompany/query",page(10,1));
  }

  @Test void unrelatedDisabledAndAmbiguousMainWarehousesCannotLabelTheBranch() throws Exception {
    branchAndMain();
    when(client.query(eq("/open/wms/partner/query"),any())).thenReturn(json("""
        {"code":0,"data":{"datas":[{"co_id":10,"wms_co_id":20},
          {"co_id":10,"wms_co_id":10,"is_main":true,"status":"停用"},{"co_id":30,"wms_co_id":30,"is_main":true}]}}
        """),json("""
        {"code":0,"data":{"datas":[{"co_id":10,"wms_co_id":20},
          {"co_id":10,"wms_co_id":10,"is_main":true},{"co_id":10,"wms_co_id":11,"is_main":true}]}}
        """),json("""
        {"code":0,"data":{"datas":[{"wms_co_id":20},{"wms_co_id":10,"is_main":true}]}}
        """));
    for(int i=0;i<3;i++) assertFalse(service.logisticsCatalog(20).get(0).has("displayName"));
    verify(client,times(3)).query(eq("/open/logisticscompany/query"),any());
  }

  @Test void uploadValidationNeverUsesOrFetchesMainDisplayNames() throws Exception {
    branchAndMain();
    var branch=request("SF.5","顺丰速运_5").put("wms_co_id",20);
    assertDoesNotThrow(()->service.requireLogistics(branch));
    assertThrows(ApiException.class,()->service.requireLogistics(branch.put("logistics_company","顺丰到付")));
    verify(client,never()).query("/open/logisticscompany/query",page(10,1));
  }

  @Test void validatesTheWarehouseBeforeReadingTheCatalog() {
    assertThrows(ApiException.class,()->service.logisticsCatalog(0));
    assertThrows(ApiException.class,()->service.logisticsCatalog(-1));
    assertThrows(ApiException.class,()->service.logisticsCatalog(999));
    verify(client,never()).query(eq("/open/logisticscompany/query"),any());
  }

  @Test void defaultWarehouseArrangementNeverDependsOnTheLogisticsCatalog() {
    when(client.query(eq("/open/logisticscompany/query"),any())).thenThrow(new ApiException(503,"目录不可用"));
    assertDoesNotThrow(()->service.requireLogistics(mapper.createObjectNode().put("wms_co_id",15136229)));
    verifyNoInteractions(client);
    assertThrows(ApiException.class,()->service.requireLogistics(request("SF.5","顺丰到付")));
  }

  @Test void selectedCodeAndNameMustMatchTheSameWarehouseCatalog() {
    assertDoesNotThrow(()->service.requireLogistics(request("SF.5","顺丰到付")));
    assertDoesNotThrow(()->service.requireLogistics(request("ZTZS","自提自送")));
    assertThrows(ApiException.class,()->service.requireLogistics(request("SF.5","顺丰速运")));
    assertThrows(ApiException.class,()->service.requireLogistics(request("OTHER","自造物流")));
    var partial=request("SF.5","顺丰到付");partial.remove("logistics_company");
    assertThrows(ApiException.class,()->service.requireLogistics(partial));
    assertThrows(ApiException.class,()->service.requireLogistics(request("SF.5","顺丰到付").put("wms_co_id",999)));
  }

  @Test void completesPaginationBeforeReturningAndRejectsAmbiguousCodes() throws Exception {
    when(client.query(eq("/open/logisticscompany/query"),any())).thenReturn(
        json("{\"code\":0,\"data\":{\"datas\":[{\"lc_id\":\"SF\",\"lc_name\":\"顺丰速运\"}],\"has_next\":true}}"),
        json("{\"code\":0,\"data\":{\"datas\":[{\"lc_id\":\"SF.5\",\"lc_name\":\"顺丰到付\"}],\"has_next\":false}}"));
    assertEquals(2,service.logisticsCatalog(15136229).size());
    verify(client).query(eq("/open/logisticscompany/query"),eq(Map.of("wms_co_id",15136229L,"page_index",2,"page_size",50)));
    when(client.query(eq("/open/logisticscompany/query"),any())).thenReturn(json("{\"code\":0,\"data\":{\"datas\":[{\"lc_id\":\"SF\",\"lc_name\":\"顺丰\"},{\"lc_id\":\"SF\",\"lc_name\":\"另一个名称\"}],\"has_next\":false}}"));
    assertThrows(ApiException.class,()->service.logisticsCatalog(15136229));
  }

  @Test void rejectsFailedPartialAndMalformedCatalogResponsesInsteadOfClaimingAvailability() throws Exception {
    for(String body:new String[]{"{\"code\":500}","{\"code\":0,\"data\":{\"datas\":[],\"has_next\":\"false\"}}",
        "{\"code\":0,\"data\":{\"datas\":{},\"has_next\":false}}",
        "{\"code\":0,\"data\":{\"datas\":[{\"lc_id\":123,\"lc_name\":\"物流\"}],\"has_next\":false}}"}) {
      when(client.query(eq("/open/logisticscompany/query"),any())).thenReturn(json(body));
      assertThrows(ApiException.class,()->service.logisticsCatalog(15136229),body);
    }
    when(client.query(eq("/open/logisticscompany/query"),any())).thenReturn(
        json("{\"code\":0,\"data\":{\"datas\":[],\"has_next\":true}}"))
        .thenThrow(new ApiException("第二页查询失败"));
    assertThrows(ApiException.class,()->service.logisticsCatalog(15136229));
  }
}
