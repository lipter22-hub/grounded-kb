package com.zhiyuan.kb.document.service;

import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文档上传服务：校验文件、落盘、写入 document 元数据。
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
    private final Path storageDir;
    private final DataSize maxFileSize;

    /**
     * 构造上传服务。
     *
     * @param documentMapper 文档 Mapper
     * @param storageDir     文件落盘目录
     * @param maxFileSize    单文件大小上限
     */
    public DocumentService(DocumentMapper documentMapper,
                           @Value("${app.storage-dir:./data/uploads}") String storageDir,
                           @Value("${spring.servlet.multipart.max-file-size:20MB}") DataSize maxFileSize) {
        this.documentMapper = documentMapper;
        this.storageDir = Paths.get(storageDir).toAbsolutePath().normalize();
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

        Path storedPath = null;
        try {
            Files.createDirectories(storageDir);
            storedPath = storageDir.resolve(UUID.randomUUID().toString());
            try (InputStream inputStream = file.getInputStream()) {
                Files.copy(inputStream, storedPath, StandardCopyOption.REPLACE_EXISTING);
            }

            DocumentEntity entity = new DocumentEntity();
            entity.setOriginalName(originalName);
            entity.setStoredPath(storedPath.toString());
            entity.setContentType(file.getContentType());
            entity.setSizeBytes(file.getSize());
            entity.setStatus(STATUS_UPLOADED);
            documentMapper.insert(entity);

            log.info("文档上传成功 id={}, name={}, storedPath={}", entity.getId(), originalName, storedPath);
            return new DocumentUploadResponse(entity.getId(), entity.getOriginalName(), entity.getStatus());
        } catch (IOException e) {
            deleteQuietly(storedPath);
            log.error("文档落盘失败 name={}, storedPath={}", originalName, storedPath, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件保存失败，请稍后重试");
        } catch (RuntimeException e) {
            // 元数据写入失败时清理已落盘文件，避免产生孤儿文件
            deleteQuietly(storedPath);
            throw e;
        }
    }

    /**
     * 清洗文件名：去掉路径部分与控制字符，并限制长度，防止路径穿越与超长入库失败。
     *
     * @param originalFilename 客户端提交的原始文件名
     * @return 可安全入库的文件名
     */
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

    /**
     * 提取小写扩展名（不含点），无扩展名时返回空串。
     *
     * @param fileName 文件名
     * @return 小写扩展名
     */
    static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("清理落盘文件失败 path={}", path, e);
        }
    }
}
