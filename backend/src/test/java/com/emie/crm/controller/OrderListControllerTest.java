package com.emie.crm.controller;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.common.exception.ApiExceptionHandler;
import com.emie.crm.security.Actor;
import com.emie.crm.security.AuthService;
import com.emie.crm.service.OrderListService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OrderListControllerTest {
  private AuthService auth;
  private OrderListService service;
  private MockMvc mvc;
  private final Actor actor = new Actor("reader", "销售", Set.of("business.read"));

  @BeforeEach void setup() {
    auth = mock(AuthService.class); service = mock(OrderListService.class);
    when(auth.actor(any())).thenReturn(actor);
    when(service.list(anyInt(), anyInt(), any(), any())).thenReturn(new ObjectMapper().createObjectNode()
        .put("displayOnly", true).put("revision", 4).put("total", 0));
    when(service.export(any(), any())).thenReturn("\uFEFF\"id\",\"note\"\r\n\"n1\",\"some text\"");
    mvc = MockMvcBuilders.standaloneSetup(new OrderListController(auth, service))
        .setControllerAdvice(new ApiExceptionHandler()).build();
  }

  @Test void listIsPrivateAndPassesEveryFilterAndPaginationParameter() throws Exception {
    mvc.perform(get("/api/orders/list").param("page", "3").param("pageSize", "50").param("q", "query")
        .param("type", "all").param("customer", "客户甲").param("status", "草稿").param("owner", "张三")
        .param("updatedFrom", "2026-12-01").param("updatedTo", "2026-12-11").param("sort", "asc"))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "private, no-store"))
        .andExpect(jsonPath("$.displayOnly").value(true));
    verify(service).list(3, 50, new OrderListService.Filters("query", "all", "客户甲", "草稿", "张三", "2026-12-01", "2026-12-11", "asc"), actor);
  }

  @Test void filteredListDefaultsToNewestFirst() throws Exception {
    mvc.perform(get("/api/orders/list").param("customer", "客户甲")).andExpect(status().isOk());
    verify(service).list(1, 20, new OrderListService.Filters("", "销售订单", "客户甲", "", "", "", "", "desc"), actor);
  }

  @Test void exportReturnsUtf8CsvAndPassesFiltersWithoutPagination() throws Exception {
    mvc.perform(get("/api/orders/export").param("q", "needle").param("page", "2").param("pageSize", "1"))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "private, no-store"))
        .andExpect(content().contentType("text/csv;charset=UTF-8"))
        .andExpect(header().string("Content-Disposition", "attachment; filename=orders.csv"))
        .andExpect(content().string("\uFEFF\"id\",\"note\"\r\n\"n1\",\"some text\""));
    verify(service).export(new OrderListService.Filters("needle", "销售订单", "", "", "", "", "", "desc"), actor);
  }

  @Test void unauthenticatedListAndExportCannotReadBusinessData() throws Exception {
    when(auth.actor(any())).thenThrow(new ApiException(401, "请先登录"));
    mvc.perform(get("/api/orders/list")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/orders/export")).andExpect(status().isUnauthorized());
    verifyNoInteractions(service);
  }
}
