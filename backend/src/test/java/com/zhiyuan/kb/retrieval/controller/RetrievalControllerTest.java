package com.zhiyuan.kb.retrieval.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.retrieval.RetrievalService;
import com.zhiyuan.kb.retrieval.dto.SearchResponse;
import com.zhiyuan.kb.retrieval.dto.SearchResult;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * RetrievalController 的 MVC 切片测试：验证 JSON 绑定与统一响应/异常映射。
 */
@WebMvcTest(controllers = RetrievalController.class,
        excludeFilters = @org.springframework.context.annotation.ComponentScan.Filter(
                type = org.springframework.context.annotation.FilterType.ASSIGNABLE_TYPE,
                classes = com.zhiyuan.kb.common.ratelimit.RateLimitFilter.class))
class RetrievalControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RetrievalService retrievalService;

    @Test
    void search_returnsUnifiedResponse() throws Exception {
        when(retrievalService.search(any())).thenReturn(new SearchResponse("评测", List.of(
                new SearchResult(1L, "doc.md", 10L, 0, "评测",
                        "评测指标定义", 0.9, 1, 3.2, 1, 0.03))));

        mockMvc.perform(post("/api/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"评测\",\"topK\":3}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.query").value("评测"))
                .andExpect(jsonPath("$.data.results[0].documentName").value("doc.md"))
                .andExpect(jsonPath("$.data.results[0].vectorRank").value(1))
                .andExpect(jsonPath("$.data.results[0].keywordRank").value(1));
    }

    @Test
    void search_blankQuery_returns400() throws Exception {
        when(retrievalService.search(any())).thenThrow(
                new BusinessException(HttpStatus.BAD_REQUEST, "查询内容不能为空"));

        mockMvc.perform(post("/api/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"   \"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("查询内容不能为空"));
    }
}
