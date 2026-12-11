package com.zhiyuan.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import com.zhiyuan.kb.storage.FileStorage;
import java.io.IOException;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 文档处理管道：读取 OSS 文件 → 解析 → 切块 → 写 document_chunk → 更新状态。
 *
 * <p>状态机：UPLOADED/FAILED --CAS--> PARSING --> CHUNKED（成功）或 FAILED（失败）。
 * CAS 更新带状态条件，保证同一文档不会被重复处理；FAILED 允许重新触发。</p>
 *
 * <p>解析是耗时操作，入口 {@link #parseAsync(Long)} 由线程池异步执行；核心同步方法
 * {@link #process(Long)} 也可直接调用于手动重试/测试。</p>
 */
@Service
public class DocumentProcessingService {

    private static final Logger log = LoggerFactory.getLogger(DocumentProcessingService.class);

    /** error_message 列是 TEXT，截断到 500 字符避免异常栈信息过大。 */
    private static final int MAX_ERROR_MESSAGE_LENGTH = 500;

    private final DocumentMapper documentMapper;
    private final DocumentChunkMapper chunkMapper;
    private final FileStorage fileStorage;
    private final List<DocumentParser> parsers;
    private final ChunkSplitter chunkSplitter;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;

    public DocumentProcessingService(DocumentMapper documentMapper,
                                     DocumentChunkMapper chunkMapper,
                                     FileStorage fileStorage,
                                     List<DocumentParser> parsers,
                                     ChunkSplitter chunkSplitter,
                                     PlatformTransactionManager transactionManager,
                                     ObjectMapper objectMapper) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.fileStorage = fileStorage;
        this.parsers = parsers;
        this.chunkSplitter = chunkSplitter;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.objectMapper = objectMapper;
    }

    /**
     * 异步入口：提交到 documentExecutor 线程池处理，异常只记录不抛出（状态已落库）。
     */
    @Async("documentExecutor")
    public void parseAsync(Long documentId) {
        try {
            process(documentId);
        } catch (RuntimeException e) {
            log.error("文档异步解析失败 id={}", documentId, e);
        }
    }

    /**
     * 同步执行一次解析处理。成功时状态变 CHUNKED，失败时状态变 FAILED 并写入原因。
     *
     * @param documentId 文档 ID
     */
    public void process(Long documentId) {
        DocumentEntity document = documentMapper.selectById(documentId);
        if (document == null) {
            log.warn("文档不存在，跳过解析 id={}", documentId);
            return;
        }

        // CAS 抢占：只有 UPLOADED / FAILED 能被处理；并发重复触发时只有一个会成功
        int claimed = documentMapper.update(null, Wrappers.<DocumentEntity>lambdaUpdate()
                .set(DocumentEntity::getStatus, DocumentStatus.PARSING)
                .set(DocumentEntity::getUpdatedAt, OffsetDateTime.now())
                .eq(DocumentEntity::getId, documentId)
                .in(DocumentEntity::getStatus, DocumentStatus.UPLOADED, DocumentStatus.FAILED));
        if (claimed == 0) {
            log.info("文档当前状态为 {}，跳过重复解析 id={}", document.getStatus(), documentId);
            return;
        }

        try {
            parseAndPersist(document);
        } catch (RuntimeException e) {
            markFailed(documentId, e);
            throw e;
        }
    }

    private void parseAndPersist(DocumentEntity document) {
        String extension = DocumentService.extensionOf(document.getOriginalName());
        DocumentParser parser = parsers.stream()
                .filter(candidate -> candidate.supports(extension))
                .findFirst()
                .orElseThrow(() -> new DocumentParseException("没有可用的解析器: " + document.getOriginalName()));

        byte[] content = readContent(document);
        List<ParsedBlock> blocks = parser.parse(content, extension);
        List<ChunkDraft> chunks = chunkSplitter.split(blocks);
        if (chunks.isEmpty()) {
            throw new DocumentParseException("文档中没有可解析的文本内容（可能是扫描件或空文件）");
        }
        persistChunks(document.getId(), chunks);
    }

    private byte[] readContent(DocumentEntity document) {
        try (InputStream in = fileStorage.open(document.getStorageKey())) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new DocumentParseException("读取文件失败: " + document.getStorageKey(), e);
        }
    }

    /**
     * 事务内：清掉旧 chunk → 批量插入新 chunk → 状态改为 CHUNKED。
     * 保证「chunk 数据」和「文档状态」要么一起成功，要么一起失败。
     */
    private void persistChunks(Long documentId, List<ChunkDraft> chunks) {
        transactionTemplate.executeWithoutResult(status -> {
            chunkMapper.delete(Wrappers.<DocumentChunkEntity>lambdaQuery()
                    .eq(DocumentChunkEntity::getDocumentId, documentId));
            int index = 0;
            for (ChunkDraft chunk : chunks) {
                chunkMapper.insertChunk(documentId, index++, chunk.content(),
                        chunk.tokenCount(), toMetadataJson(chunk));
            }
            documentMapper.update(null, Wrappers.<DocumentEntity>lambdaUpdate()
                    .set(DocumentEntity::getStatus, DocumentStatus.CHUNKED)
                    .set(DocumentEntity::getErrorMessage, null)
                    .set(DocumentEntity::getUpdatedAt, OffsetDateTime.now())
                    .eq(DocumentEntity::getId, documentId));
        });
        log.info("文档解析切块完成 id={}, chunks={}", documentId, chunks.size());
    }

    /** 失败落库：独立事务，避免与已回滚的写入混在一起。 */
    private void markFailed(Long documentId, RuntimeException error) {
        // 解析器抛出的中文提示优先展示；其它异常则回溯最底层原因
        String message = error instanceof DocumentParseException && error.getMessage() != null
                ? error.getMessage()
                : describe(error);
        log.warn("文档解析失败 id={}, reason={}", documentId, message);
        try {
            transactionTemplate.executeWithoutResult(status -> documentMapper.update(null,
                    Wrappers.<DocumentEntity>lambdaUpdate()
                            .set(DocumentEntity::getStatus, DocumentStatus.FAILED)
                            .set(DocumentEntity::getErrorMessage, message)
                            .set(DocumentEntity::getUpdatedAt, OffsetDateTime.now())
                            .eq(DocumentEntity::getId, documentId)));
        } catch (RuntimeException e) {
            log.error("写入失败状态时出错 id={}", documentId, e);
        }
    }

    /** 把切块的定位信息序列化成 jsonb 写入 metadata。 */
    private String toMetadataJson(ChunkDraft chunk) {
        ObjectNode node = objectMapper.createObjectNode();
        if (chunk.page() != null) {
            node.put("page", chunk.page());
        }
        if (chunk.heading() != null) {
            node.put("heading", chunk.heading());
        }
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            log.warn("切块 metadata 序列化失败，写空对象", e);
            return "{}";
        }
    }

    /** 取最底层异常信息，截断到 500 字符。 */
    private static String describe(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        if (message == null || message.isBlank()) {
            message = root.getClass().getSimpleName();
        }
        return message.length() > MAX_ERROR_MESSAGE_LENGTH
                ? message.substring(0, MAX_ERROR_MESSAGE_LENGTH)
                : message;
    }
}
