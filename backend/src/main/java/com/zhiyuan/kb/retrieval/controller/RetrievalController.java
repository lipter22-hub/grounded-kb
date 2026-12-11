package com.zhiyuan.kb.retrieval.controller;

import com.zhiyuan.kb.common.api.ApiResponse;
import com.zhiyuan.kb.retrieval.RetrievalService;
import com.zhiyuan.kb.retrieval.dto.SearchRequest;
import com.zhiyuan.kb.retrieval.dto.SearchResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 检索接口：混合召回（向量 + BM25 + RRF）。
 */
@RestController
@RequestMapping("/api/search")
public class RetrievalController {

    private final RetrievalService retrievalService;

    public RetrievalController(RetrievalService retrievalService) {
        this.retrievalService = retrievalService;
    }

    /**
     * 执行一次混合召回。
     *
     * @param request 查询文本与 topK/候选数
     * @return 融合后的检索结果
     */
    @PostMapping
    public ApiResponse<SearchResponse> search(@RequestBody SearchRequest request) {
        return ApiResponse.success(retrievalService.search(request));
    }
}
