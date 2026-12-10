package com.zhiyuan.kb.document.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.unit.DataSize;

/**
 * DocumentService 单元测试：不依赖数据库，Mapper 使用 Mockito 模拟。
 */
class DocumentServiceTest {

    @TempDir
    Path tempDir;

    private DocumentMapper documentMapper;
    private DocumentService documentService;

    @BeforeEach
    void setUp() {
        documentMapper = mock(DocumentMapper.class);
        when(documentMapper.insert(any(DocumentEntity.class))).thenAnswer(invocation -> {
            DocumentEntity entity = invocation.getArgument(0);
            entity.setId(1L);
            return 1;
        });
        documentService = new DocumentService(documentMapper, tempDir.toString(), DataSize.ofMegabytes(20));
    }

    @Test
    void upload_validFile_savesFileAndMetadata() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "需求文档.md", "text/markdown", "# 知源知识库".getBytes(StandardCharsets.UTF_8));

        DocumentUploadResponse response = documentService.upload(file);

        assertThat(response.id()).isEqualTo(1L);
        assertThat(response.originalName()).isEqualTo("需求文档.md");
        assertThat(response.status()).isEqualTo(DocumentService.STATUS_UPLOADED);

        ArgumentCaptor<DocumentEntity> captor = ArgumentCaptor.forClass(DocumentEntity.class);
        verify(documentMapper).insert(captor.capture());
        DocumentEntity saved = captor.getValue();
        assertThat(saved.getOriginalName()).isEqualTo("需求文档.md");
        assertThat(saved.getContentType()).isEqualTo("text/markdown");
        assertThat(saved.getSizeBytes()).isEqualTo(file.getSize());
        assertThat(saved.getStatus()).isEqualTo(DocumentService.STATUS_UPLOADED);

        Path storedPath = Path.of(saved.getStoredPath());
        assertThat(storedPath).exists();
        assertThat(Files.readString(storedPath)).isEqualTo("# 知源知识库");
        assertThat(storedPath.getFileName().toString())
                .as("存储文件名应为 UUID")
                .matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(storedPath.normalize())
                .as("落盘路径必须在存储目录内")
                .startsWith(tempDir.toAbsolutePath().normalize());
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
    }

    @Test
    void upload_pathTraversalFileName_sanitized() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "../../evil.pdf", "application/pdf", "pdf-content".getBytes(StandardCharsets.UTF_8));

        DocumentUploadResponse response = documentService.upload(file);

        assertThat(response.originalName()).isEqualTo("evil.pdf");
        ArgumentCaptor<DocumentEntity> captor = ArgumentCaptor.forClass(DocumentEntity.class);
        verify(documentMapper).insert(captor.capture());
        Path storedPath = Path.of(captor.getValue().getStoredPath());
        assertThat(storedPath.normalize().startsWith(tempDir.toAbsolutePath().normalize())).isTrue();
        assertThat(storedPath).exists();
    }

    @Test
    void upload_windowsStyleTraversalFileName_sanitized() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "..\\..\\windows\\system32\\evil.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "docx-content".getBytes(StandardCharsets.UTF_8));

        DocumentUploadResponse response = documentService.upload(file);

        assertThat(response.originalName()).isEqualTo("evil.docx");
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
    }

    @Test
    void upload_whenMetadataInsertFails_removesSavedFile() throws Exception {
        when(documentMapper.insert(any(DocumentEntity.class))).thenThrow(new IllegalStateException("db down"));
        MockMultipartFile file = new MockMultipartFile(
                "file", "test.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> documentService.upload(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("db down");

        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files).isEmpty();
        }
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
