package com.zhiyuan.kb.document.controller;

import com.zhiyuan.kb.common.api.ApiResponse;
import com.zhiyuan.kb.document.dto.ChunkPageResponse;
import com.zhiyuan.kb.document.dto.DocumentResponse;
import com.zhiyuan.kb.document.dto.DocumentStatusSummary;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.service.DocumentService;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文档接口：上传、列表、详情、切块分页、手动重新解析、删除。
 */
@RestController
@RequestMapping("/api/documents")
public class DocumentController {

    private final DocumentService documentService;

    public DocumentController(DocumentService documentService) {
        this.documentService = documentService;
    }

    /**
     * 上传文档（multipart/form-data，字段名 file）。
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<DocumentUploadResponse> upload(@RequestParam("file") MultipartFile file) {
        return ApiResponse.success(documentService.upload(file));
    }

    /** 文档列表。 */
    @GetMapping
    public ApiResponse<List<DocumentResponse>> list() {
        return ApiResponse.success(documentService.listDocuments());
    }

    /** 各状态文档数汇总（前端任务看板 / 运维排查用）。 */
    @GetMapping("/summary")
    public ApiResponse<DocumentStatusSummary> summary() {
        return ApiResponse.success(documentService.summary());
    }

    /** 文档详情。 */
    @GetMapping("/{id}")
    public ApiResponse<DocumentResponse> get(@PathVariable Long id) {
        return ApiResponse.success(documentService.getDocument(id));
    }

    /**
     * 分页查看文档切块。
     *
     * @param id   文档 ID
     * @param page 页码（从 1 开始，默认 1）
     * @param size 每页条数（1~100，默认 50）
     */
    @GetMapping("/{id}/chunks")
    public ApiResponse<ChunkPageResponse> chunks(@PathVariable Long id,
                                                 @RequestParam(defaultValue = "1") int page,
                                                 @RequestParam(defaultValue = "50") int size) {
        return ApiResponse.success(documentService.listChunks(id, page, size));
    }

    /** 手动重新解析（仅 UPLOADED/FAILED 状态允许）。 */
    @PostMapping("/{id}/parse")
    public ApiResponse<DocumentResponse> reparse(@PathVariable Long id) {
        return ApiResponse.success(documentService.reparse(id));
    }

    /**
     * 删除文档（切块、元数据、存储文件一并清理，并使问答缓存失效）。不存在返回 404。
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        documentService.deleteDocument(id);
        return ApiResponse.success(null);
    }
}
