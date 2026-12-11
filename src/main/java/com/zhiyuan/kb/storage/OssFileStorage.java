package com.zhiyuan.kb.storage;

import com.aliyun.oss.ClientException;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.model.ObjectMetadata;
import com.zhiyuan.kb.common.exception.BusinessException;
import com.zhiyuan.kb.config.OssProperties;
import java.io.InputStream;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 阿里云 OSS 文件存储实现。
 *
 * <p>对象 key 形如 {@code documents/<UUID>.<扩展名>}；异常统一包装为 BusinessException，
 * delete 失败只告警不抛（对象不存在视为成功）。</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.oss", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OssFileStorage implements FileStorage {

    private static final Logger log = LoggerFactory.getLogger(OssFileStorage.class);

    private final OSS ossClient;
    private final OssProperties properties;

    public OssFileStorage(OSS ossClient, OssProperties properties) {
        this.ossClient = ossClient;
        this.properties = properties;
    }

    @Override
    public String store(InputStream in, String originalName, long sizeBytes, String contentType) {
        String key = buildKey(originalName);
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentLength(sizeBytes);
        metadata.setContentType(StringUtils.hasText(contentType) ? contentType : "application/octet-stream");
        try {
            ossClient.putObject(properties.getBucket(), key, in, metadata);
        } catch (OSSException | ClientException e) {
            log.warn("OSS 上传失败 bucket={}, key={}", properties.getBucket(), key, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件存储失败，请稍后重试");
        }
        log.info("OSS 上传成功 bucket={}, key={}, size={}", properties.getBucket(), key, sizeBytes);
        return key;
    }

    @Override
    public InputStream open(String key) {
        try {
            return ossClient.getObject(properties.getBucket(), key).getObjectContent();
        } catch (OSSException e) {
            if ("NoSuchKey".equals(e.getErrorCode())) {
                throw new BusinessException(HttpStatus.NOT_FOUND, "文件不存在: " + key);
            }
            log.warn("OSS 读取失败 bucket={}, key={}", properties.getBucket(), key, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件读取失败，请稍后重试");
        } catch (ClientException e) {
            log.warn("OSS 读取失败（网络/客户端）bucket={}, key={}", properties.getBucket(), key, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件读取失败，请稍后重试");
        }
    }

    @Override
    public void delete(String key) {
        try {
            ossClient.deleteObject(properties.getBucket(), key);
        } catch (RuntimeException e) {
            log.warn("OSS 删除失败 bucket={}, key={}", properties.getBucket(), key, e);
        }
    }

    /** 生成对象 key：{@code <keyPrefix>/<UUID>.<小写扩展名>}。 */
    private String buildKey(String originalName) {
        String prefix = properties.getKeyPrefix() == null ? "" : properties.getKeyPrefix().trim();
        if (!prefix.isEmpty() && !prefix.endsWith("/")) {
            prefix = prefix + "/";
        }
        String extension = extensionOf(originalName);
        return prefix + UUID.randomUUID() + (extension.isEmpty() ? "" : "." + extension);
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
