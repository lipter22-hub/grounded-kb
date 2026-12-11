package com.zhiyuan.kb.document.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.unit.DataSize;

/**
 * DocumentService 单元测试：不依赖数据库与 OSS，Mapper / FileStorage 均使用 Mockito 模拟。
 */
class DocumentServiceTest {

    /** store 成功时返回的固定对象 key。 */
    private static final String STORED_KEY = "documents/4f87e2a1-0000-4000-8000-000000000001.pdf";

    private DocumentMapper documentMapper;
    private FileStorage fileStorage;
    private DocumentService documentService;

    @BeforeEach
    void setUp() {
        documentMapper = mock(DocumentMapper.class);
        when(documentMapper.insert(any(DocumentEntity.class))).thenAnswer(invocation -> {
            DocumentEntity entity = invocation.getArgument(0);
            entity.setId(1L);
            return 1;
        });
        fileStorage = mock(FileStorage.class);
        when(fileStorage.store(any(InputStream.class), any(), anyLong(), any()))
                .thenReturn(STORED_KEY);
        documentService = new DocumentService(documentMapper, fileStorage, DataSize.ofMegabytes(20));
    }

    @Test
    void upload_validFile_storesObjectAndMetadata() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "需求文档.md", "text/markdown", "# 知源知识库".getBytes(StandardCharsets.UTF_8));

        DocumentUploadResponse response = documentService.upload(file);

        assertThat(response.id()).isEqualTo(1L);
        assertThat(response.originalName()).isEqualTo("需求文档.md");
        assertThat(response.status()).isEqualTo(DocumentService.STATUS_UPLOADED);

        // FileStorage.store 收到的入参应来自上传文件
        verify(fileStorage).store(any(InputStream.class), eq("需求文档.md"), eq(file.getSize()), eq("text/markdown"));

        ArgumentCaptor<DocumentEntity> captor = ArgumentCaptor.forClass(DocumentEntity.class);
        verify(documentMapper).insert(captor.capture());
        DocumentEntity saved = captor.getValue();
        assertThat(saved.getOriginalName()).isEqualTo("需求文档.md");
        assertThat(saved.getContentType()).isEqualTo("text/markdown");
        assertThat(saved.getSizeBytes()).isEqualTo(file.getSize());
        assertThat(saved.getStatus()).isEqualTo(DocumentService.STATUS_UPLOADED);
        assertThat(saved.getStorageKey()).isEqualTo(STORED_KEY);
    }

    @Test
    void upload_emptyFile_rejected() {
        MockMultipartFile file = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);

        assertThatThrownBy(() -> documentService.upload(file))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(ex.getMessage()).isEqualTo("文件不能为空");
                });
        verify(documentMapper, never()).insert(any(DocumentEntity.class));
        verify(fileStorage, never()).store(any(), any(), anyLong(), any());
    }

    @Test
    void upload_unsupportedExtension_rejected() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "virus.exe", "application/octet-stream", "MZ".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> documentService.upload(file))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
                    assertThat(ex.getMessage()).contains("不支持的文件类型");
                });
        verify(documentMapper, never()).insert(any(DocumentEntity.class));
        verify(fileStorage, never()).store(any(), any(), anyLong(), any());
    }

    @Test
    void upload_pathTraversalFileName_sanitized() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "../../evil.pdf", "application/pdf", "pdf-content".getBytes(StandardCharsets.UTF_8));

        DocumentUploadResponse response = documentService.upload(file);

        assertThat(response.originalName()).isEqualTo("evil.pdf");
        verify(fileStorage).store(any(InputStream.class), eq("evil.pdf"), eq(file.getSize()), eq("application/pdf"));

        ArgumentCaptor<DocumentEntity> captor = ArgumentCaptor.forClass(DocumentEntity.class);
        verify(documentMapper).insert(captor.capture());
        assertThat(captor.getValue().getStorageKey()).isEqualTo(STORED_KEY);
    }

    @Test
    void upload_windowsStyleTraversalFileName_sanitized() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "..\\..\\windows\\system32\\evil.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "docx-content".getBytes(StandardCharsets.UTF_8));

        DocumentUploadResponse response = documentService.upload(file);

        assertThat(response.originalName()).isEqualTo("evil.docx");
        verify(fileStorage).store(any(InputStream.class), eq("evil.docx"), eq(file.getSize()),
                eq("application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
    }

    @Test
    void upload_oversizedFile_rejected() {
        int maxBytes = (int) DataSize.ofMegabytes(20).toBytes();
        MockMultipartFile file = new MockMultipartFile(
                "file", "big.pdf", "application/pdf", new byte[maxBytes + 1]);

        assertThatThrownBy(() -> documentService.upload(file))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
        verify(documentMapper, never()).insert(any(DocumentEntity.class));
        verify(fileStorage, never()).store(any(), any(), anyLong(), any());
    }

    @Test
    void upload_whenMetadataInsertFails_deletesStoredObject() {
        when(documentMapper.insert(any(DocumentEntity.class))).thenThrow(new IllegalStateException("db down"));
        MockMultipartFile file = new MockMultipartFile(
                "file", "test.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> documentService.upload(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("db down");

        // 元数据写库失败时必须删掉已上传的 OSS 对象，避免孤儿文件
        verify(fileStorage).delete(STORED_KEY);
    }

    @Test
    void sanitizeFileName_edgeCases() {
        assertThat(DocumentService.sanitizeFileName(null)).isEqualTo("unnamed");
        assertThat(DocumentService.sanitizeFileName("   ")).isEqualTo("unnamed");
        assertThat(DocumentService.sanitizeFileName("..")).isEqualTo("unnamed");
        assertThat(DocumentService.sanitizeFileName("../../a.pdf")).isEqualTo("a.pdf");
        assertThat(DocumentService.sanitizeFileName("C:\\temp\\b.md")).isEqualTo("b.md");
        assertThat(DocumentService.sanitizeFileName("a\u0000b.txt")).isEqualTo("ab.txt");
    }
}
