package com.zhiyuan.kb.document.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.cache.AnswerCache;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.DocumentStatus;
import com.zhiyuan.kb.document.chunk.ChunkDraft;
import com.zhiyuan.kb.document.chunk.ChunkSplitter;
import com.zhiyuan.kb.document.entity.DocumentChunkEntity;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentChunkMapper;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import com.zhiyuan.kb.document.parser.DocumentParseException;
import com.zhiyuan.kb.document.parser.DocumentParser;
import com.zhiyuan.kb.document.parser.ParsedBlock;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.embedding.EmbeddingException;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * DocumentProcessingService 单元测试：解析器 / 切块器 / 向量客户端 / 存储 / Mapper / 缓存全部 Mockito 模拟，
 * 验证处理流水线状态更新、事务边界以及「文档处理导致问答缓存失效」的钩子。
 */
class DocumentProcessingServiceTest {

    private static final String STORAGE_KEY = "documents/sample.md";

    private DocumentMapper documentMapper;
    private DocumentChunkMapper chunkMapper;
    private FileStorage fileStorage;
    private DocumentParser parser;
    private ChunkSplitter chunkSplitter;
    private EmbeddingClient embeddingClient;
    private PlatformTransactionManager transactionManager;
    private AnswerCache answerCache;
    private DocumentProcessingService service;

    @BeforeEach
    void setUp() {
        documentMapper = mock(DocumentMapper.class);
        chunkMapper = mock(DocumentChunkMapper.class);
        fileStorage = mock(FileStorage.class);
        parser = mock(DocumentParser.class);
        chunkSplitter = mock(ChunkSplitter.class);
        embeddingClient = mock(EmbeddingClient.class);
        transactionManager = mock(PlatformTransactionManager.class);
        answerCache = mock(AnswerCache.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        service = new DocumentProcessingService(documentMapper, chunkMapper, fileStorage,
                List.of(parser), chunkSplitter, embeddingClient, transactionManager,
                new ObjectMapper(), answerCache);

        // 默认 happy-path 桩：md 文件 → 1 个段落块 → 1 个切块 → 1 个向量
        when(documentMapper.update(any(), any())).thenReturn(1);
        when(fileStorage.open(STORAGE_KEY))
                .thenAnswer(invocation -> new ByteArrayInputStream("正文段落".getBytes(StandardCharsets.UTF_8)));
        when(parser.supports("md")).thenReturn(true);
        when(parser.parse(any(byte[].class), eq("md")))
                .thenReturn(List.of(new ParsedBlock("正文段落", 1, "标题")));
        when(chunkSplitter.split(anyList()))
                .thenReturn(List.of(new ChunkDraft("正文", 1, "标题", 2)));
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk(10L, "正文")));
        when(embeddingClient.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f, 0.2f}));
        when(embeddingClient.dimensions()).thenReturn(2);
    }

    @Test
    void process_success_persistsChunksEmbedsAndInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.UPLOADED));

        service.process(1L);

        // 读取文件并解析
        verify(fileStorage).open(STORAGE_KEY);
        verify(parser).parse(any(byte[].class), eq("md"));
        verify(chunkSplitter).split(anyList());

        // 切块落库：先清旧切块，再按序号 0 插入，metadata 写入 page/heading
        verify(chunkMapper).delete(any());
        ArgumentCaptor<String> metadataCaptor = ArgumentCaptor.forClass(String.class);
        verify(chunkMapper).insertChunk(eq(1L), eq(0), eq("正文"), eq(2), metadataCaptor.capture());
        assertThat(metadataCaptor.getValue()).contains("\"page\":1").contains("\"heading\":\"标题\"");

        // 向量写入
        verify(embeddingClient).embedAll(List.of("正文"));
        verify(chunkMapper).updateEmbedding(eq(10L), anyString());

        // 状态更新：CAS 抢占 → CHUNKED → EMBEDDED，共 3 次
        verify(documentMapper, times(3)).update(any(), any());

        // 语料落库成功 → 问答缓存失效
        verify(answerCache).bumpVersion();
    }

    @Test
    void process_embeddingFailure_marksFailedAndStillInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.UPLOADED));
        when(embeddingClient.embedAll(anyList())).thenThrow(new EmbeddingException("向量化失败(测试)"));

        assertThatThrownBy(() -> service.process(1L))
                .isInstanceOf(EmbeddingException.class)
                .hasMessage("向量化失败(测试)");

        // 切块在向量化之前已提交：语料已变，失败路径同样要失效缓存
        verify(chunkMapper).insertChunk(eq(1L), eq(0), eq("正文"), eq(2), anyString());
        verify(chunkMapper, never()).updateEmbedding(anyLong(), anyString());
        // CAS + CHUNKED + FAILED
        verify(documentMapper, times(3)).update(any(), any());
        verify(answerCache).bumpVersion();
    }

    @Test
    void process_embeddingCountMismatch_marksFailedAndInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.UPLOADED));
        when(embeddingClient.embedAll(anyList()))
                .thenReturn(List.of(new float[]{0.1f}, new float[]{0.2f}));

        assertThatThrownBy(() -> service.process(1L))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("向量数量与切块数量不一致");

        verify(chunkMapper, never()).updateEmbedding(anyLong(), anyString());
        verify(answerCache).bumpVersion();
    }

    @Test
    void process_parseFailure_marksFailedAndInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.UPLOADED));
        when(parser.parse(any(byte[].class), eq("md"))).thenThrow(new DocumentParseException("文件已损坏"));

        assertThatThrownBy(() -> service.process(1L))
                .isInstanceOf(DocumentParseException.class)
                .hasMessage("文件已损坏");

        // 解析阶段失败：切块/向量都未写入，但失败处理也会 bump（保持实现简单，额外一次失效无副作用）
        verify(chunkMapper, never()).delete(any());
        verify(chunkMapper, never()).insertChunk(anyLong(), anyInt(), anyString(), anyInt(), anyString());
        verify(embeddingClient, never()).embedAll(anyList());
        verify(documentMapper, times(2)).update(any(), any());
        verify(answerCache).bumpVersion();
    }

    @Test
    void process_missingParser_marksFailedAndInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.xyz", DocumentStatus.UPLOADED));

        assertThatThrownBy(() -> service.process(1L))
                .isInstanceOf(DocumentParseException.class)
                .hasMessageContaining("没有可用的解析器");

        verify(fileStorage, never()).open(anyString());
        verify(chunkMapper, never()).insertChunk(anyLong(), anyInt(), anyString(), anyInt(), anyString());
        verify(answerCache).bumpVersion();
    }

    @Test
    void process_emptyChunks_marksFailedAndInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.UPLOADED));
        when(chunkSplitter.split(anyList())).thenReturn(List.of());

        assertThatThrownBy(() -> service.process(1L))
                .isInstanceOf(DocumentParseException.class)
                .hasMessageContaining("没有可解析的文本内容");

        verify(chunkMapper, never()).insertChunk(anyLong(), anyInt(), anyString(), anyInt(), anyString());
        verify(answerCache).bumpVersion();
    }

    @Test
    void process_readFileFailure_marksFailedAndInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.UPLOADED));
        when(fileStorage.open(STORAGE_KEY))
                .thenThrow(new BusinessException(HttpStatus.NOT_FOUND, "文件不存在: " + STORAGE_KEY));

        assertThatThrownBy(() -> service.process(1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("文件不存在");

        verify(parser, never()).parse(any(byte[].class), anyString());
        verify(chunkMapper, never()).insertChunk(anyLong(), anyInt(), anyString(), anyInt(), anyString());
        verify(documentMapper, times(2)).update(any(), any());
        verify(answerCache).bumpVersion();
    }

    @Test
    void process_documentNotFound_doesNothing() {
        when(documentMapper.selectById(1L)).thenReturn(null);

        assertThatCode(() -> service.process(1L)).doesNotThrowAnyException();

        verify(documentMapper, never()).update(any(), any());
        verify(fileStorage, never()).open(anyString());
        verify(answerCache, never()).bumpVersion();
    }

    @Test
    void process_alreadyClaimedByOtherTask_skipsProcessing() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.PARSING));
        when(documentMapper.update(any(), any())).thenReturn(0);

        assertThatCode(() -> service.process(1L)).doesNotThrowAnyException();

        // 只做了 CAS 抢占，未解析、未建切块、未失效缓存
        verify(documentMapper, times(1)).update(any(), any());
        verify(fileStorage, never()).open(anyString());
        verify(chunkMapper, never()).insertChunk(anyLong(), anyInt(), anyString(), anyInt(), anyString());
        verify(answerCache, never()).bumpVersion();
    }

    @Test
    void process_whenCacheBumpFails_stillCompletes() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.UPLOADED));
        doThrow(new IllegalStateException("redis down")).when(answerCache).bumpVersion();

        // 缓存不可用不能影响文档处理结果
        assertThatCode(() -> service.process(1L)).doesNotThrowAnyException();

        verify(chunkMapper).insertChunk(eq(1L), eq(0), eq("正文"), eq(2), anyString());
        verify(chunkMapper).updateEmbedding(eq(10L), anyString());
        verify(answerCache).bumpVersion();
    }

    @Test
    void parseAsync_whenProcessingFails_swallowsExceptionAndInvalidatesCache() {
        when(documentMapper.selectById(1L)).thenReturn(sampleDocument(1L, "sample.md", DocumentStatus.UPLOADED));
        when(parser.parse(any(byte[].class), eq("md"))).thenThrow(new DocumentParseException("文件已损坏"));

        // 异步入口内部吞掉异常（状态已落库为 FAILED），不向线程池抛出
        assertThatCode(() -> service.parseAsync(1L)).doesNotThrowAnyException();

        verify(documentMapper, times(2)).update(any(), any());
        verify(answerCache).bumpVersion();
    }

    private static DocumentChunkEntity chunk(Long id, String content) {
        DocumentChunkEntity entity = new DocumentChunkEntity();
        entity.setId(id);
        entity.setDocumentId(1L);
        entity.setChunkIndex(0);
        entity.setContent(content);
        entity.setTokenCount(2);
        return entity;
    }

    private static DocumentEntity sampleDocument(Long id, String originalName, String status) {
        DocumentEntity entity = new DocumentEntity();
        entity.setId(id);
        entity.setOriginalName(originalName);
        entity.setStorageKey(STORAGE_KEY);
        entity.setContentType("text/markdown");
        entity.setSizeBytes(10L);
        entity.setStatus(status);
        return entity;
    }
}
