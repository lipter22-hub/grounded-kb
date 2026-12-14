package com.zhiyuan.kb.document.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.service.DocumentService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * DocumentController 的 MVC 切片测试：只验证请求绑定与统一响应/异常映射。
 */
@WebMvcTest(controllers = DocumentController.class,
        excludeFilters = @org.springframework.context.annotation.ComponentScan.Filter(
                type = org.springframework.context.annotation.FilterType.ASSIGNABLE_TYPE,
                classes = com.zhiyuan.kb.common.ratelimit.RateLimitFilter.class))
class DocumentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DocumentService documentService;

    @Test
    void upload_returnsUnifiedSuccessResponse() throws Exception {
        when(documentService.upload(any())).thenReturn(new DocumentUploadResponse(1L, "test.pdf", "UPLOADED"));
        MockMultipartFile file = new MockMultipartFile(
                "file", "test.pdf", "application/pdf", "%PDF-1.7".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.id").value(1))
                .andExpect(jsonPath("$.data.originalName").value("test.pdf"))
                .andExpect(jsonPath("$.data.status").value("UPLOADED"));
    }

    @Test
    void upload_missingFilePart_returns400() throws Exception {
        mockMvc.perform(multipart("/api/documents"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("缺少必填参数 file"));
    }

    @Test
    void upload_unsupportedType_returns415() throws Exception {
        when(documentService.upload(any())).thenThrow(
                new BusinessException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "不支持的文件类型，仅支持 pdf、docx、txt、md"));
        MockMultipartFile file = new MockMultipartFile(
                "file", "virus.exe", "application/octet-stream", new byte[]{1, 2, 3});

        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(415))
                .andExpect(jsonPath("$.message").value("不支持的文件类型，仅支持 pdf、docx、txt、md"));
    }

    @Test
    void delete_returnsUnifiedSuccessResponse() throws Exception {
        mockMvc.perform(delete("/api/documents/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data").isEmpty());
        verify(documentService).deleteDocument(1L);
    }

    @Test
    void delete_notFound_returns404() throws Exception {
        doThrow(new BusinessException(HttpStatus.NOT_FOUND, "文档不存在: 99"))
                .when(documentService).deleteDocument(99L);

        mockMvc.perform(delete("/api/documents/99"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("文档不存在: 99"));
    }

    @Test
    void responsesCarryTraceIdHeader() throws Exception {
        when(documentService.listDocuments()).thenReturn(List.of());

        // 未带请求头：生成 32 位 hex 并回写响应头
        mockMvc.perform(get("/api/documents"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Trace-Id", Matchers.matchesPattern("[0-9a-f]{32}")));
        // 合法请求头：原样复用
        mockMvc.perform(get("/api/documents").header("X-Trace-Id", "trace-abc_1"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Trace-Id", "trace-abc_1"));
    }
}
