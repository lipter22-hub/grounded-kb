package com.zhiyuan.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiyuan.kb.cache.AnswerCache;
import com.zhiyuan.kb.cache.NoOpAnswerCache;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.DocumentStatus;
import com.zhiyuan.kb.document.dto.ChunkPageResponse;
import com.zhiyuan.kb.document.dto.DocumentChunkResponse;
import com.zhiyuan.kb.document.dto.DocumentResponse;
import com.zhiyuan.kb.document.dto.DocumentStatusSummary;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.entity.DocumentChunkEntity;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentChunkCount;
import com.zhiyuan.kb.document.mapper.DocumentChunkMapper;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import com.zhiyuan.kb.document.mapper.DocumentStatusCount;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文档服务：上传（校验 → 写 OSS → 写元数据 → 异步触发解析）+ 文档/切块查询 + 手动重新解析 + 删除。
 *
 * <p>语料变更（删除文档、触发重新解析）后调用 {@link AnswerCache#bumpVersion()} 使问答缓存失效；
 * 缓存异常只告警，不影响文档操作结果。</p>
 */
@Service
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    /** 支持的文档扩展名。 */
    public static final Set<String> ALLOWED_EXTENSIONS = Set.of("pdf", "docx", "txt", "md");

    private static final int ORIGINAL_NAME_MAX_LENGTH = 255;

    private static final int CHUNK_PAGE_SIZE_MAX = 100;

    private final DocumentMapper documentMapper;
    private final DocumentChunkMapper chunkMapper;
    private final FileStorage fileStorage;
    private final DocumentProcessingService processingService;
    private final DataSize maxFileSize;
    private final AnswerCache answerCache;

    /** 兼容旧调用方/单测的 5 参构造器：不接缓存（NoOp），不失效问答缓存。 */
    public DocumentService(DocumentMapper documentMapper,
                           DocumentChunkMapper chunkMapper,
                           FileStorage fileStorage,
                           DocumentProcessingService processingService,
                           @Value("${spring.servlet.multipart.max-file-size:20MB}") DataSize maxFileSize) {
        this(documentMapper, chunkMapper, fileStorage, processingService, maxFileSize, new NoOpAnswerCache());
    }

    @Autowired
    public DocumentService(DocumentMapper documentMapper,
                           DocumentChunkMapper chunkMapper,
                           FileStorage fileStorage,
                           DocumentProcessingService processingService,
                           @Value("${spring.servlet.multipart.max-file-size:20MB}") DataSize maxFileSize,
                           AnswerCache answerCache) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.fileStorage = fileStorage;
        this.processingService = processingService;
        this.maxFileSize = maxFileSize;
        this.answerCache = answerCache;
    }

    /**
     * 上传文档：校验 → 存 OSS → 写元数据 → 异步触发解析。
     *
     * @param file 上传的文件
     * @return 文档 ID、清洗后的文件名与状态（UPLOADED）
     */
    public DocumentUploadResponse upload(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException("文件不能为空");
        }
        if (file.getSize() > maxFileSize.toBytes()) {
            throw new BusinessException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "上传文件超过大小限制（最大 " + maxFileSize.toMegabytes() + "MB）");
        }

        String originalName = sanitizeFileName(file.getOriginalFilename());
        String extension = extensionOf(originalName);
        if (!ALLOWED_EXTENSIONS.contains(extension)) {
            throw new BusinessException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "不支持的文件类型，仅支持 pdf、docx、txt、md");
        }
        // 扩展名只是第一道校验：把 .exe 改名成 .pdf 的文件在这里提前拦截，避免进解析器后才失败
        validateMagicBytes(file, extension);

        String key = null;                          // 只有 store 成功后才非 null
        try (InputStream in = file.getInputStream()) {
            // ① 存 OSS，返回对象 key
            key = fileStorage.store(in, originalName, file.getSize(), file.getContentType());

            DocumentEntity entity = new DocumentEntity();
            entity.setOriginalName(originalName);
            entity.setStorageKey(key);
            entity.setContentType(file.getContentType());
            entity.setSizeBytes(file.getSize());
            entity.setStatus(DocumentStatus.UPLOADED);
            documentMapper.insert(entity);

            log.info("文档上传成功 id={}, name={}, key={}", entity.getId(), originalName, key);

            // ② 元数据入库成功后再触发异步解析（失败不影响上传结果，可手动重试）
            try {
                processingService.parseAsync(entity.getId());
            } catch (RuntimeException e) {
                log.warn("触发异步解析失败，可手动重试 id={}", entity.getId(), e);
            }
            return new DocumentUploadResponse(entity.getId(), entity.getOriginalName(), entity.getStatus());
        } catch (IOException e) {
            // 现在 IOException 只可能来自 file.getInputStream()
            deleteQuietly(key);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件读取失败，请稍后重试");
        } catch (RuntimeException e) {
            // 落 OSS 后、插库失败 → 删掉对象，避免孤儿文件
            deleteQuietly(key);
            throw e;
        }
    }

    /** 文档列表，按上传时间倒序（id 倒序）；切块数一次批量查询，避免逐文档 count 的 N+1。 */
    public List<DocumentResponse> listDocuments() {
        List<DocumentEntity> rows = documentMapper.selectList(Wrappers.<DocumentEntity>lambdaQuery()
                .orderByDesc(DocumentEntity::getId));
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, Long> chunkCounts = loadChunkCounts(rows.stream().map(DocumentEntity::getId).toList());
        return rows.stream()
                .map(row -> toResponse(row, chunkCounts.getOrDefault(row.getId(), 0L)))
                .toList();
    }

    /** 文档详情（含 chunk 数）。 */
    public DocumentResponse getDocument(Long id) {
        return toResponse(requireDocument(id));
    }

    /**
     * 分页查询文档切块。
     *
     * @param id   文档 ID
     * @param page 页码，从 1 开始
     * @param size 每页条数，1~100
     */
    public ChunkPageResponse listChunks(Long id, int page, int size) {
        requireDocument(id);
        if (page < 1) {
            throw new BusinessException("page 必须从 1 开始");
        }
        if (size < 1 || size > CHUNK_PAGE_SIZE_MAX) {
            throw new BusinessException("size 必须在 1 到 " + CHUNK_PAGE_SIZE_MAX + " 之间");
        }

        long total = chunkMapper.selectCount(Wrappers.<DocumentChunkEntity>lambdaQuery()
                .eq(DocumentChunkEntity::getDocumentId, id));
        int totalPages = (int) ((total + size - 1) / size);
        List<DocumentChunkEntity> rows = chunkMapper.selectPageChunks(id, size, (long) (page - 1) * size);
        List<DocumentChunkResponse> items = rows.stream()
                .map(row -> new DocumentChunkResponse(row.getDocumentId(), row.getChunkIndex(),
                        row.getContent(), row.getTokenCount(), row.getMetadata()))
                .toList();
        return new ChunkPageResponse(total, page, size, totalPages, items);
    }

    /**
     * 手动重新解析：只允许 UPLOADED / FAILED 状态，返回触发后的文档信息（状态可能已是 PARSING）。
     */
    public DocumentResponse reparse(Long id) {
        DocumentEntity document = requireDocument(id);
        String status = document.getStatus();
        if (!DocumentStatus.UPLOADED.equals(status) && !DocumentStatus.FAILED.equals(status)) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "当前状态为 " + status + "，只有 UPLOADED/FAILED 可以重新解析");
        }
        processingService.parseAsync(id);
        // 重新解析会重建切块/向量，语料已进入变更流程：立即递增缓存版本，旧答案不再命中
        bumpCacheVersion("重新解析 id=" + id);
        return getDocument(id);
    }

    /**
     * 删除文档：删切块 → 删文档行 → 删存储文件（失败只告警）→ 失效问答缓存。
     *
     * <p>切块显式删除：V1 迁移的外键虽带 {@code ON DELETE CASCADE}，这里不依赖数据库级联，
     * 便于测试/更换数据库时行为一致。删除与「正在进行的异步解析」并发时：异步任务后续的
     * 切块写入可能因外键约束失败、状态更新影响 0 行（均不报错），失败信息只落在日志里，
     * 不会把已删除的文档写回。</p>
     *
     * @param id 文档 ID
     * @throws BusinessException 文档不存在时返回 404
     */
    @Transactional
    public void deleteDocument(Long id) {
        DocumentEntity document = requireDocument(id);
        // ① 删切块（不依赖外键级联）
        chunkMapper.delete(Wrappers.<DocumentChunkEntity>lambdaQuery()
                .eq(DocumentChunkEntity::getDocumentId, id));
        // ② 删文档元数据
        documentMapper.deleteById(id);
        // ③ 删存储文件：失败只记录 warn，不影响数据库删除结果
        deleteQuietly(document.getStorageKey());
        // ④ 语料已变化，旧缓存答案全部失效
        bumpCacheVersion("删除文档 id=" + id);
        log.info("文档删除成功 id={}, name={}", id, document.getOriginalName());
    }

    /**
     * 各状态文档数汇总，供前端任务看板与运维排查使用。
     *
     * @return 总数 + 按固定状态顺序的计数
     */
    public DocumentStatusSummary summary() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String status : List.of(DocumentStatus.UPLOADED, DocumentStatus.PARSING,
                DocumentStatus.CHUNKED, DocumentStatus.EMBEDDED, DocumentStatus.FAILED)) {
            byStatus.put(status, 0L);
        }
        long total = 0L;
        // GROUP BY 在数据库里聚合，不把全表状态拉进内存
        for (DocumentStatusCount row : documentMapper.countByStatus()) {
            byStatus.put(row.getStatus(), row.getAmount());
            total += row.getAmount();
        }
        return new DocumentStatusSummary(total, byStatus);
    }

    private DocumentEntity requireDocument(Long id) {
        DocumentEntity document = id == null ? null : documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "文档不存在: " + id);
        }
        return document;
    }

    private DocumentResponse toResponse(DocumentEntity document) {
        Long chunkCount = chunkMapper.selectCount(Wrappers.<DocumentChunkEntity>lambdaQuery()
                .eq(DocumentChunkEntity::getDocumentId, document.getId()));
        return toResponse(document, chunkCount == null ? 0L : chunkCount);
    }

    private DocumentResponse toResponse(DocumentEntity document, long chunkCount) {
        return new DocumentResponse(document.getId(), document.getOriginalName(),
                document.getContentType(), document.getSizeBytes(), document.getStatus(),
                document.getErrorMessage(), chunkCount, document.getCreatedAt());
    }

    /** 批量查询文档切块数，返回「文档 ID → 切块数」映射。 */
    private Map<Long, Long> loadChunkCounts(List<Long> documentIds) {
        Map<Long, Long> counts = new HashMap<>();
        for (DocumentChunkCount row : chunkMapper.countByDocumentIds(documentIds)) {
            counts.put(row.getDocumentId(), row.getChunkCount());
        }
        return counts;
    }

    /**
     * 校验文件头与扩展名是否匹配：pdf 必须以 {@code %PDF-} 开头，docx 必须是 zip 容器（{@code PK\x03\x04}）。
     * 只拦截明显改名的文件；txt/md 是纯文本，不做格式校验。
     */
    private static void validateMagicBytes(MultipartFile file, String extension) {
        if (!"pdf".equals(extension) && !"docx".equals(extension)) {
            return;
        }
        byte[] head;
        try (InputStream in = file.getInputStream()) {
            head = in.readNBytes(8);
        } catch (IOException e) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件读取失败，请稍后重试");
        }
        if ("pdf".equals(extension)) {
            boolean validPdf = head.length >= 5
                    && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F' && head[4] == '-';
            if (!validPdf) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "文件内容与扩展名不符（不是有效的 pdf 文件）");
            }
            return;
        }
        boolean validZip = head.length >= 4
                && head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4;
        if (!validZip) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "文件内容与扩展名不符（不是有效的 docx 文件）");
        }
    }

    private void deleteQuietly(String key) {
        if (key == null) {
            return;
        }
        try {
            fileStorage.delete(key);
        } catch (RuntimeException e) {
            log.warn("清理 OSS 对象失败 key={}", key, e);
        }
    }

    /**
     * 递增问答缓存版本；缓存未启用/Redis 不可用时只记日志，不影响主流程。
     */
    private void bumpCacheVersion(String reason) {
        try {
            answerCache.bumpVersion();
            log.info("语料变更，已递增问答缓存版本（{}）", reason);
        } catch (RuntimeException e) {
            log.warn("递增问答缓存版本失败（{}），已忽略", reason, e);
        }
    }

    static String sanitizeFileName(String originalFilename) {
        if (originalFilename == null || originalFilename.isBlank()) {
            return "unnamed";
        }
        String name = originalFilename.replace('\\', '/');
        int lastSlash = name.lastIndexOf('/');
        if (lastSlash >= 0) {
            name = name.substring(lastSlash + 1);
        }
        name = name.replaceAll("\\p{Cntrl}", "").trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            return "unnamed";
        }
        if (name.length() > ORIGINAL_NAME_MAX_LENGTH) {
            String extension = extensionOf(name);
            String suffix = extension.isEmpty() ? "" : "." + extension;
            name = name.substring(0, ORIGINAL_NAME_MAX_LENGTH - suffix.length()) + suffix;
        }
        return name;
    }

    static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
