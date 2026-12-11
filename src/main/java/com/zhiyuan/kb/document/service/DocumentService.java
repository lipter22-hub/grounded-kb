package com.zhiyuan.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.DocumentStatus;
import com.zhiyuan.kb.document.dto.ChunkPageResponse;
import com.zhiyuan.kb.document.dto.DocumentChunkResponse;
import com.zhiyuan.kb.document.dto.DocumentResponse;
import com.zhiyuan.kb.document.dto.DocumentStatusSummary;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.entity.DocumentChunkEntity;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentChunkMapper;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文档服务：上传（校验 → 写 OSS → 写元数据 → 异步触发解析）+ 文档/切块查询 + 手动重新解析。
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

    public DocumentService(DocumentMapper documentMapper,
                           DocumentChunkMapper chunkMapper,
                           FileStorage fileStorage,
                           DocumentProcessingService processingService,
                           @Value("${spring.servlet.multipart.max-file-size:20MB}") DataSize maxFileSize) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.fileStorage = fileStorage;
        this.processingService = processingService;
        this.maxFileSize = maxFileSize;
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

    /** 文档列表，按上传时间倒序（id 倒序）。 */
    public List<DocumentResponse> listDocuments() {
        return documentMapper.selectList(Wrappers.<DocumentEntity>lambdaQuery()
                        .orderByDesc(DocumentEntity::getId))
                .stream()
                .map(this::toResponse)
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
        List<DocumentChunkEntity> rows = chunkMapper.selectList(Wrappers.<DocumentChunkEntity>lambdaQuery()
                .eq(DocumentChunkEntity::getDocumentId, id)
                .orderByAsc(DocumentChunkEntity::getChunkIndex)
                .last("LIMIT " + size + " OFFSET " + (long) (page - 1) * size));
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
        return getDocument(id);
    }

    /**
     * 各状态文档数汇总，供前端任务看板与运维排查使用。
     *
     * @return 总数 + 按固定状态顺序的计数
     */
    public DocumentStatusSummary summary() {
        List<DocumentEntity> rows = documentMapper.selectList(Wrappers.<DocumentEntity>lambdaQuery()
                .select(DocumentEntity::getStatus));
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String status : List.of(DocumentStatus.UPLOADED, DocumentStatus.PARSING,
                DocumentStatus.CHUNKED, DocumentStatus.EMBEDDED, DocumentStatus.FAILED)) {
            byStatus.put(status, 0L);
        }
        for (DocumentEntity row : rows) {
            byStatus.merge(row.getStatus(), 1L, Long::sum);
        }
        return new DocumentStatusSummary(rows.size(), byStatus);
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
        return new DocumentResponse(document.getId(), document.getOriginalName(),
                document.getContentType(), document.getSizeBytes(), document.getStatus(),
                document.getErrorMessage(), chunkCount, document.getCreatedAt());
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
