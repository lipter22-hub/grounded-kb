package com.zhiyuan.kb.storage;

import com.zhiyuan.kb.common.exception.BusinessException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 本地磁盘文件存储实现（Docker / 无 OSS 环境使用）。
 *
 * <p>由 {@code app.storage.type=local} 开启；配合 {@code app.oss.enabled=false} 关闭
 * {@link OssFileStorage}，保证容器内只有一个 {@link FileStorage}。根目录取
 * {@code app.storage.local-path}（默认 {@code data/documents}），相对路径相对于进程工作目录。</p>
 *
 * <p>行为与 OSS 版对齐：</p>
 * <ul>
 *   <li>对象 key 形如 {@code yyyy/MM/dd/<UUID>.<小写扩展名>}，按日期分目录、UUID 保证唯一；</li>
 *   <li>{@code store} 自动创建父目录，IO 失败包装为 500 BusinessException；</li>
 *   <li>{@code open} 文件不存在返回 404 BusinessException（文案与 OSS 版一致）；</li>
 *   <li>{@code delete} 文件不存在视为成功，失败只 warn 不抛；</li>
 *   <li>所有 key 先规范化再校验必须落在根目录内，拒绝 {@code ..}、绝对路径、盘符等穿越尝试。</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "app.storage", name = "type", havingValue = "local")
public class LocalFileStorage implements FileStorage {

    private static final Logger log = LoggerFactory.getLogger(LocalFileStorage.class);

    /** 扩展名白名单：最长 16 位字母数字，避免把路径分隔符等危险字符带进文件名。 */
    private static final Pattern SAFE_EXTENSION = Pattern.compile("^[a-z0-9]{1,16}$");

    private final Path root;

    public LocalFileStorage(StorageProperties properties) {
        String configured = StringUtils.hasText(properties.getLocalPath())
                ? properties.getLocalPath().trim()
                : "data/documents";
        this.root = Paths.get(configured).toAbsolutePath().normalize();
    }

    @Override
    public String store(InputStream in, String originalName, long sizeBytes, String contentType) {
        String key = buildKey(originalName);
        Path target = resolveSafely(key);
        try {
            Files.createDirectories(target.getParent());
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("本地存储写入失败 root={}, key={}", root, key, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件存储失败，请稍后重试");
        }
        log.info("本地存储上传成功 root={}, key={}, size={}", root, key, sizeBytes);
        return key;
    }

    @Override
    public InputStream open(String key) {
        Path target = requireSafeKey(key);
        if (!Files.isRegularFile(target)) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "文件不存在: " + key);
        }
        try {
            return Files.newInputStream(target);
        } catch (NoSuchFileException e) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "文件不存在: " + key);
        } catch (IOException e) {
            log.warn("本地存储读取失败 root={}, key={}", root, key, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "文件读取失败，请稍后重试");
        }
    }

    @Override
    public void delete(String key) {
        Path target;
        try {
            target = requireSafeKey(key);
        } catch (BusinessException e) {
            log.warn("本地存储删除跳过非法 key root={}, key={}", root, key);
            return;
        }
        try {
            boolean deleted = Files.deleteIfExists(target);
            if (!deleted) {
                log.debug("本地存储删除：文件本不存在 root={}, key={}", root, key);
            }
        } catch (IOException e) {
            log.warn("本地存储删除失败 root={}, key={}", root, key, e);
        }
    }

    /** 根目录（绝对、规范化），测试与排查用。 */
    public Path getRoot() {
        return root;
    }

    /** 生成对象 key：{@code yyyy/MM/dd/<UUID>.<小写扩展名>}。 */
    private static String buildKey(String originalName) {
        LocalDate today = LocalDate.now();
        String datePath = String.format("%04d/%02d/%02d", today.getYear(), today.getMonthValue(), today.getDayOfMonth());
        String extension = extensionOf(originalName);
        return datePath + "/" + UUID.randomUUID() + (extension.isEmpty() ? "" : "." + extension);
    }

    private static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        String extension = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return SAFE_EXTENSION.matcher(extension).matches() ? extension : "";
    }

    /** 校验 key 合法并解析为根目录下的绝对路径；非法时抛 400。 */
    private Path requireSafeKey(String key) {
        if (!StringUtils.hasText(key) || key.indexOf('\0') >= 0) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "非法的文件路径");
        }
        String normalized = key.replace('\\', '/').trim();
        if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*")) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "非法的文件路径");
        }
        for (String segment : normalized.split("/")) {
            if (segment.equals("..")) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "非法的文件路径");
            }
        }
        Path target;
        try {
            target = root.resolve(normalized).normalize();
        } catch (RuntimeException e) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "非法的文件路径");
        }
        if (!target.startsWith(root) || target.equals(root)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "非法的文件路径");
        }
        return target;
    }

    /** 写入路径解析：key 由本类生成，正常不会非法；仍按同样规则兜底。 */
    private Path resolveSafely(String key) {
        return requireSafeKey(key);
    }
}
