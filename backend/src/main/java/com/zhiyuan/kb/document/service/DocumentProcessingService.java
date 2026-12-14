package com.zhiyuan.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhiyuan.kb.cache.AnswerCache;
import com.zhiyuan.kb.cache.NoOpAnswerCache;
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
import com.zhiyuan.kb.embedding.VectorFormatter;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.IOException;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 文档处理管道：读取 OSS 文件 → 解析 → 切块 → 写 document_chunk → 向量化写 embedding → 更新状态。
 *
 * <p>状态机：UPLOADED/FAILED --CAS--> PARSING --> CHUNKED（切块落库）--> EMBEDDED（向量落库），
 * 任意步骤失败进入 FAILED。CAS 更新带状态条件，保证同一文档不会被重复处理；FAILED 允许重新触发。</p>
 *
 * <p>解析是耗时操作，入口 {@link #parseAsync(Long)} 由线程池异步执行；核心同步方法
 * {@link #process(Long)} 也可直接调用于手动重试/测试。</p>
 *
 * <p>语料变更（解析/向量化成功，或失败后切块可能已落库）时调用 {@link AnswerCache#bumpVersion()}
 * 使问答缓存失效；缓存异常只告警，不影响文档处理结果。处理中文档被删除时：切块写入会因外键约束
 * 失败、状态更新影响 0 行，均不会报错，也不会把已删除的文档写回。</p>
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
    private final EmbeddingClient embeddingClient;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final AnswerCache answerCache;

    /** 兼容旧调用方/单测的 8 参构造器：不接缓存（NoOp），不失效问答缓存。 */
    public DocumentProcessingService(DocumentMapper documentMapper,
                                     DocumentChunkMapper chunkMapper,
                                     FileStorage fileStorage,
                                     List<DocumentParser> parsers,
                                     ChunkSplitter chunkSplitter,
                                     EmbeddingClient embeddingClient,
                                     PlatformTransactionManager transactionManager,
                                     ObjectMapper objectMapper) {
        this(documentMapper, chunkMapper, fileStorage, parsers, chunkSplitter, embeddingClient,
                transactionManager, objectMapper, new NoOpAnswerCache());
    }

    @Autowired
    public DocumentProcessingService(DocumentMapper documentMapper,
                                     DocumentChunkMapper chunkMapper,
                                     FileStorage fileStorage,
                                     List<DocumentParser> parsers,
                                     ChunkSplitter chunkSplitter,
                                     EmbeddingClient embeddingClient,
                                     PlatformTransactionManager transactionManager,
                                     ObjectMapper objectMapper,
                                     AnswerCache answerCache) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.fileStorage = fileStorage;
        this.parsers = parsers;
        this.chunkSplitter = chunkSplitter;
        this.embeddingClient = embeddingClient;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.objectMapper = objectMapper;
        this.answerCache = answerCache;
    }

    /**
     * 异步入口：提交到 documentExecutor 线程池处理，异常只记录不抛出（状态已落库）。
     */
    @Async("documentExecutor")
    public void parseAsync(Long documentId) {
        try {
            process(documentId);
        } catch (RuntimeException e) {
            log.error("文档异步处理失败 id={}", documentId, e);
        }
    }

    /**
     * 同步执行一次完整处理。成功时状态变 EMBEDDED，失败时状态变 FAILED 并写入原因。
     *
     * @param documentId 文档 ID
     */
    public void process(Long documentId) {
        DocumentEntity document = documentMapper.selectById(documentId);
        if (document == null) {
            log.warn("文档不存在，跳过处理 id={}", documentId);
            return;
        }

        // CAS 抢占：只有 UPLOADED / FAILED 能被处理；并发重复触发时只有一个会成功
        int claimed = documentMapper.update(null, Wrappers.<DocumentEntity>lambdaUpdate()
                .set(DocumentEntity::getStatus, DocumentStatus.PARSING)
                .set(DocumentEntity::getUpdatedAt, OffsetDateTime.now())
                .eq(DocumentEntity::getId, documentId)
                .in(DocumentEntity::getStatus, DocumentStatus.UPLOADED, DocumentStatus.FAILED));
        if (claimed == 0) {
            log.info("文档当前状态为 {}，跳过重复处理 id={}", document.getStatus(), documentId);
            return;
        }

        try {
            parseAndPersist(document);
            // 切块与向量已落库：语料发生变更，旧答案立即失效
            bumpCacheVersion("解析/向量化完成 id=" + documentId);
        } catch (RuntimeException e) {
            markFailed(documentId, e);
            // 失败前切块可能已经落库（例如向量化失败时解析+切块已提交），语料已变，同样失效缓存
            bumpCacheVersion("解析/向量化失败 id=" + documentId);
            throw e;
        }
    }

    /** 解析 → 切块（落库，状态 CHUNKED） → 向量化（落库，状态 EMBEDDED）。 */
    private void parseAndPersist(DocumentEntity document) {
        // 看看文件是什么后缀名
        String extension = DocumentService.extensionOf(document.getOriginalName());
        // 查看是否能找到后缀名 相当于增强for循环遍历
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
        embedChunks(document.getId());
    }

    private byte[] readContent(DocumentEntity document) {
        // InputStream in = fileStorage.open(document.getStorageKey()) 这个放到括号里面是因为需要手动关闭 放到 try 里面会自动关闭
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

    /**
     * 向量化：读出该文档全部 chunk → 批量调 embedding 客户端 → 事务内写入向量并置 EMBEDDED。
     *
     * <p>embedding 是外部 HTTP 调用，不放在事务里，避免长事务；写入阶段才开事务。</p>
     */
    private void embedChunks(Long documentId) {
        List<DocumentChunkEntity> chunks = chunkMapper.selectList(
                Wrappers.<DocumentChunkEntity>lambdaQuery()
                        .eq(DocumentChunkEntity::getDocumentId, documentId)
                        .orderByAsc(DocumentChunkEntity::getChunkIndex));
        if (chunks.isEmpty()) {
            throw new EmbeddingException("文档没有可向量化的切块");
        }

        List<String> texts = chunks.stream().map(DocumentChunkEntity::getContent).toList();
        List<float[]> vectors = embeddingClient.embedAll(texts);
        if (vectors.size() != chunks.size()) {
            throw new EmbeddingException("向量数量与切块数量不一致：chunks=" + chunks.size()
                    + "，vectors=" + vectors.size());
        }

        transactionTemplate.executeWithoutResult(status -> {
            for (int i = 0; i < chunks.size(); i++) {
                chunkMapper.updateEmbedding(chunks.get(i).getId(),
                        VectorFormatter.toPgVectorLiteral(vectors.get(i)));
            }
            documentMapper.update(null, Wrappers.<DocumentEntity>lambdaUpdate()
                    .set(DocumentEntity::getStatus, DocumentStatus.EMBEDDED)
                    .set(DocumentEntity::getEmbeddedAt, OffsetDateTime.now())
                    .set(DocumentEntity::getErrorMessage, null)
                    .set(DocumentEntity::getUpdatedAt, OffsetDateTime.now())
                    .eq(DocumentEntity::getId, documentId));
        });
        log.info("文档向量化完成 id={}, chunks={}, dims={}", documentId, chunks.size(),
                embeddingClient.dimensions());
    }

    /** 失败落库：独立事务，避免与已回滚的写入混在一起。 */
    private void markFailed(Long documentId, RuntimeException error) {
        // 解析/向量化抛出的中文提示优先展示；其它异常则回溯最底层原因
        String message = (error instanceof DocumentParseException || error instanceof EmbeddingException)
                && error.getMessage() != null ? error.getMessage() : describe(error);
        log.warn("文档处理失败 id={}, reason={}", documentId, message);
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

    /**
     * 递增问答缓存版本；缓存未启用/Redis 不可用时只记日志，不影响文档处理结果。
     */
    private void bumpCacheVersion(String reason) {
        try {
            answerCache.bumpVersion();
            log.info("语料变更，已递增问答缓存版本（{}）", reason);
        } catch (RuntimeException e) {
            log.warn("递增问答缓存版本失败（{}），已忽略", reason, e);
        }
    }
}
