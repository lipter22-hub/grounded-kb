package com.zhiyuan.kb.document.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.service.DocumentService;
import java.nio.charset.StandardCharsets;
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
}
