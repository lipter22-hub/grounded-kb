package com.zhiyuan.kb.document.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zhiyuan.kb.cache.AnswerCache;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.DocumentStatus;
import com.zhiyuan.kb.document.dto.DocumentResponse;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentChunkCount;
import com.zhiyuan.kb.document.mapper.DocumentChunkMapper;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.unit.DataSize;

/**
 * DocumentService 单元测试：不依赖数据库与 OSS，Mapper / FileStorage / 解析管道均使用 Mockito 模拟。
 */
class DocumentServiceTest {

    /** store 成功时返回的固定对象 key。 */
    private static final String STORED_KEY = "documents/4f87e2a1-0000-4000-8000-000000000001.pdf";

    private DocumentMapper documentMapper;
    private DocumentChunkMapper chunkMapper;
    private FileStorage fileStorage;
    private DocumentProcessingService processingService;
    private AnswerCache answerCache;
    private DocumentService documentService;

    @BeforeEach
    void setUp() {
        documentMapper = mock(DocumentMapper.class);
        when(documentMapper.insert(any(DocumentEntity.class))).thenAnswer(invocation -> {
            DocumentEntity entity = invocation.getArgument(0);
            entity.setId(1L);
            return 1;
        });
        chunkMapper = mock(DocumentChunkMapper.class);
        when(chunkMapper.selectCount(any())).thenReturn(0L);
        when(chunkMapper.countByDocumentIds(any())).thenReturn(List.of());
        fileStorage = mock(FileStorage.class);
        when(fileStorage.store(any(InputStream.class), any(), anyLong(), any()))
                .thenReturn(STORED_KEY);
        processingService = mock(DocumentProcessingService.class);
        answerCache = mock(AnswerCache.class);
        documentService = new DocumentService(documentMapper, chunkMapper, fileStorage,
                processingService, DataSize.ofMegabytes(20), answerCache);
    }

    @Test
    void upload_validFile_storesObjectAndMetadata() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "需求文档.md", "text/markdown", "# 知源知识库".getBytes(StandardCharsets.UTF_8));

        DocumentUploadResponse response = documentService.upload(file);

        assertThat(response.id()).isEqualTo(1L);
        assertThat(response.originalName()).isEqualTo("需求文档.md");
        assertThat(response.status()).isEqualTo(DocumentStatus.UPLOADED);

        // FileStorage.store 收到的入参应来自上传文件
        verify(fileStorage).store(any(InputStream.class), eq("需求文档.md"), eq(file.getSize()), eq("text/markdown"));

        ArgumentCaptor<DocumentEntity> captor = ArgumentCaptor.forClass(DocumentEntity.class);
        verify(documentMapper).insert(captor.capture());
        DocumentEntity saved = captor.getValue();
        assertThat(saved.getOriginalName()).isEqualTo("需求文档.md");
        assertThat(saved.getContentType()).isEqualTo("text/markdown");
        assertThat(saved.getSizeBytes()).isEqualTo(file.getSize());
        assertThat(saved.getStatus()).isEqualTo(DocumentStatus.UPLOADED);
        assertThat(saved.getStorageKey()).isEqualTo(STORED_KEY);

        // 入库成功后应触发一次异步解析
        verify(processingService).parseAsync(1L);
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
        verify(processingService, never()).parseAsync(anyLong());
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
                "file", "../../evil.pdf", "application/pdf", "%PDF-1.7 fake".getBytes(StandardCharsets.UTF_8));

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
                "PK\u0003\u0004fake docx".getBytes(StandardCharsets.UTF_8));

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
        verify(processingService, never()).parseAsync(anyLong());
    }

    @Test
    void upload_fakePdfWithInvalidMagicBytes_rejected() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "fake.pdf", "application/pdf", "MZ not a pdf".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> documentService.upload(file))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(ex.getMessage()).contains("文件内容与扩展名不符");
                });
        verify(fileStorage, never()).store(any(), any(), anyLong(), any());
        verify(documentMapper, never()).insert(any(DocumentEntity.class));
    }

    @Test
    void listDocuments_mapsChunkCountInOneBatchQuery() {
        when(documentMapper.selectList(any())).thenReturn(List.of(sampleDocument(5L, DocumentStatus.CHUNKED)));
        when(chunkMapper.countByDocumentIds(List.of(5L))).thenReturn(List.of(chunkCount(5L, 3L)));

        List<DocumentResponse> documents = documentService.listDocuments();

        assertThat(documents).hasSize(1);
        assertThat(documents.get(0).id()).isEqualTo(5L);
        assertThat(documents.get(0).chunkCount()).isEqualTo(3L);
        verify(chunkMapper).countByDocumentIds(List.of(5L));
        verify(chunkMapper, never()).selectCount(any());
    }

    @Test
    void getDocument_notFound_throws404() {
        when(documentMapper.selectById(99L)).thenReturn(null);

        assertThatThrownBy(() -> documentService.getDocument(99L))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(ex.getMessage()).contains("文档不存在");
                });
    }

    @Test
    void listChunks_invalidPage_rejected() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, DocumentStatus.CHUNKED));

        assertThatThrownBy(() -> documentService.listChunks(1L, 0, 10))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));

        assertThatThrownBy(() -> documentService.listChunks(1L, 1, 101))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void reparse_chunkedDocument_rejectedWith409() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, DocumentStatus.CHUNKED));

        assertThatThrownBy(() -> documentService.reparse(1L))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(ex.getMessage()).contains("只有 UPLOADED/FAILED 可以重新解析");
                });
        verify(processingService, never()).parseAsync(anyLong());
        verify(answerCache, never()).bumpVersion();
    }

    @Test
    void reparse_failedDocument_triggersAsync() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, DocumentStatus.FAILED));

        documentService.reparse(1L);

        verify(processingService).parseAsync(1L);
        // 重新解析会重建语料：触发缓存失效
        verify(answerCache).bumpVersion();
    }

    @Test
    void deleteDocument_removesChunksMetadataFileAndInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, DocumentStatus.EMBEDDED));

        documentService.deleteDocument(1L);

        // 切块显式删除（不依赖外键级联）
        verify(chunkMapper).delete(any());
        verify(documentMapper).deleteById(1L);
        verify(fileStorage).delete("documents/sample.md");
        verify(answerCache).bumpVersion();
    }

    @Test
    void deleteDocument_notFound_throws404AndChangesNothing() {
        when(documentMapper.selectById(99L)).thenReturn(null);

        assertThatThrownBy(() -> documentService.deleteDocument(99L))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(ex.getMessage()).contains("文档不存在");
                });
        verify(chunkMapper, never()).delete(any());
        verify(documentMapper, never()).deleteById(anyLong());
        verify(fileStorage, never()).delete(any());
        verify(answerCache, never()).bumpVersion();
    }

    @Test
    void deleteDocument_whenFileDeleteFails_stillSucceeds() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, DocumentStatus.UPLOADED));
        doThrow(new IllegalStateException("oss down")).when(fileStorage).delete("documents/sample.md");

        // 存储文件删除失败只记 warn，不影响数据库删除结果
        documentService.deleteDocument(1L);

        verify(documentMapper).deleteById(1L);
        verify(answerCache).bumpVersion();
    }

    @Test
    void deleteDocument_whenCacheBumpFails_stillSucceeds() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, DocumentStatus.UPLOADED));
        doThrow(new IllegalStateException("redis down")).when(answerCache).bumpVersion();

        // 缓存不可用不能导致删除失败
        documentService.deleteDocument(1L);

        verify(documentMapper).deleteById(1L);
        verify(fileStorage).delete("documents/sample.md");
    }

    @Test
    void deleteDocument_thenGetReturns404() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, DocumentStatus.EMBEDDED));
        documentService.deleteDocument(1L);
        when(documentMapper.selectById(1L)).thenReturn(null);

        assertThatThrownBy(() -> documentService.getDocument(1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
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

    private static DocumentChunkCount chunkCount(Long documentId, Long count) {
        DocumentChunkCount row = new DocumentChunkCount();
        row.setDocumentId(documentId);
        row.setChunkCount(count);
        return row;
    }

    private static DocumentEntity sampleDocument(Long id, String status) {        DocumentEntity entity = new DocumentEntity();
        entity.setId(id);
        entity.setOriginalName("sample.md");
        entity.setStorageKey("documents/sample.md");
        entity.setContentType("text/markdown");
        entity.setSizeBytes(10L);
        entity.setStatus(status);
        entity.setCreatedAt(OffsetDateTime.now());
        return entity;
    }
}
