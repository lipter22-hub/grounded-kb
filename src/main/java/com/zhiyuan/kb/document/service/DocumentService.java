package com.zhiyuan.kb.document.service;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.storage.FileStorage;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文档上传服务：校验文件、写入 OSS、写入 document 元数据。
 *
 * <p>Day 1 只做“上传 + 元数据”，不解析文件、不切 Chunk、不写向量。</p>
 */
@Service
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    /** Day 1 允许的文档扩展名。 */
    public static final Set<String> ALLOWED_EXTENSIONS = Set.of("pdf", "docx", "txt", "md");

    /** Day 1 固定状态：已上传、待解析。 */
    public static final String STATUS_UPLOADED = "UPLOADED";

    private static final int ORIGINAL_NAME_MAX_LENGTH = 255;

    private final DocumentMapper documentMapper;
    private final FileStorage fileStorage;
    private final DataSize maxFileSize;

    /**
     * 构造上传服务。
     *
     * @param documentMapper 文档 Mapper
     * @param fileStorage    文件存储（阿里云 OSS 实现）
     * @param maxFileSize    单文件大小上限
     */
    public DocumentService(DocumentMapper documentMapper,
                           FileStorage fileStorage,
                           @Value("${spring.servlet.multipart.max-file-size:20MB}") DataSize maxFileSize) {
        this.documentMapper = documentMapper;
        this.fileStorage = fileStorage;
        this.maxFileSize = maxFileSize;
    }

    /**
     * 上传文档：校验 → 落盘 → 写元数据。
     *
     * @param file 上传的文件
     * @return 文档 ID、清洗后的文件名与状态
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
            // ② 存 OSS，返回对象 key
            key = fileStorage.store(in, originalName, file.getSize(), file.getContentType());

            DocumentEntity entity = new DocumentEntity();
            entity.setOriginalName(originalName);
            entity.setStorageKey(key);              // OSS 对象 key；数据库列 storage_key（V2 迁移）
            entity.setContentType(file.getContentType());
            entity.setSizeBytes(file.getSize());
            entity.setStatus(STATUS_UPLOADED);
            documentMapper.insert(entity);

            log.info("文档上传成功 id={}, name={}, key={}", entity.getId(), originalName, key);
            return new DocumentUploadResponse(entity.getId(), entity.getOriginalName(), entity.getStatus());
        } catch (IOException e) {
            // 现在 IOException 只可能来自 file.getInputStream()
            deleteQuietly(key);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件读取失败，请稍后重试");
        } catch (RuntimeException e) {
            // ③ 落 OSS 后、插库失败 → 删掉对象，避免孤儿文件
            deleteQuietly(key);
            throw e;
        }
    }

    private void deleteQuietly(String key) {
        if (key == null) return;
        try { fileStorage.delete(key); }
        catch (RuntimeException e) { log.warn("清理 OSS 对象失败 key={}", key, e); }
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
