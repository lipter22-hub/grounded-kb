package com.zhiyuan.kb.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zhiyuan.kb.common.exception.BusinessException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

/**
 * LocalFileStorage 单元测试：临时目录真实读写，覆盖 key 生成、读写删、路径穿越拒绝与异常包装。
 */
class LocalFileStorageTest {

    @TempDir
    Path tempDir;

    private LocalFileStorage storage;

    @BeforeEach
    void setUp() {
        StorageProperties properties = new StorageProperties();
        properties.setType("local");
        properties.setLocalPath(tempDir.toString());
        storage = new LocalFileStorage(properties);
    }

    @Test
    void storeAndOpenRoundTrip() throws Exception {
        byte[] content = "%PDF-1.4 fake pdf bytes".getBytes(StandardCharsets.UTF_8);
        String key = storage.store(new ByteArrayInputStream(content), "报告.PDF", content.length, "application/pdf");

        assertThat(key).matches("\\d{4}/\\d{2}/\\d{2}/[0-9a-f-]{36}\\.pdf");
        assertThat(key).startsWith(expectedDatePrefix());
        assertThat(tempDir.resolve(key)).isRegularFile();
        assertThat(Files.size(tempDir.resolve(key))).isEqualTo(content.length);

        try (InputStream in = storage.open(key)) {
            assertThat(in.readAllBytes()).isEqualTo(content);
        }
    }

    @Test
    void generatesUniqueKeysForSameFileName() {
        String first = storage.store(new ByteArrayInputStream(new byte[]{1}), "same.txt", 1, "text/plain");
        String second = storage.store(new ByteArrayInputStream(new byte[]{2}), "same.txt", 1, "text/plain");

        assertThat(first).isNotEqualTo(second);
        assertThat(first).endsWith(".txt");
        assertThat(second).endsWith(".txt");
    }

    @Test
    void omitsUnsafeOrMissingExtension() {
        String noExt = storage.store(new ByteArrayInputStream(new byte[]{1}), "README", 1, "text/plain");
        String unsafeExt = storage.store(new ByteArrayInputStream(new byte[]{1}), "a.pdf/../../evil", 1, "text/plain");
        String dotInMiddle = storage.store(new ByteArrayInputStream(new byte[]{1}), "archive.tar.gz", 1, "application/gzip");

        assertThat(noExt).doesNotContain(".");
        assertThat(unsafeExt).doesNotContain(".");
        assertThat(dotInMiddle).endsWith(".gz");
    }

    @Test
    void openMissingFileThrowsNotFound() {
        assertThatThrownBy(() -> storage.open("2026/01/01/missing.pdf"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    BusinessException be = (BusinessException) e;
                    assertThat(be.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(be.getMessage()).contains("文件不存在");
                });
    }

    @Test
    void deleteRemovesFileAndIsSilentWhenMissing() {
        String key = storage.store(new ByteArrayInputStream(new byte[]{1, 2, 3}), "a.txt", 3, "text/plain");
        assertThat(tempDir.resolve(key)).isRegularFile();

        storage.delete(key);
        assertThat(tempDir.resolve(key)).doesNotExist();

        // 重复删除 / 删除不存在的 key 静默成功
        storage.delete(key);
        storage.delete("2026/01/01/not-there.pdf");
    }

    @Test
    void rejectsPathTraversalAndAbsolutePaths() throws Exception {
        Path outside = tempDir.getParent().resolve("outside-secret-" + UUID.randomUUID() + ".txt");
        Files.writeString(outside, "top-secret");
        try {
            String[] attacks = {
                    "../" + outside.getFileName(),
                    "2026/../../" + outside.getFileName(),
                    outside.toString(),
                    outside.toAbsolutePath().toString(),
                    "C:\\Windows\\win.ini",
                    "\\Windows\\win.ini",
                    "",
                    "   ",
            };
            for (String attack : attacks) {
                assertThatThrownBy(() -> storage.open(attack))
                        .as("open 应拒绝 %s", attack)
                        .isInstanceOf(BusinessException.class)
                        .satisfies(e -> assertThat(((BusinessException) e).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
                // delete 遇到非法 key 只跳过，不能删除根目录外的文件
                storage.delete(attack);
            }
            assertThat(outside).exists();
            assertThat(Files.readString(outside)).isEqualTo("top-secret");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void storeIoFailureIsWrappedAsInternalServerError() {
        InputStream failing = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("disk full");
            }
        };

        assertThatThrownBy(() -> storage.store(failing, "a.pdf", 10, "application/pdf"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    BusinessException be = (BusinessException) e;
                    assertThat(be.getStatus()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
                    assertThat(be.getMessage()).contains("文件存储失败");
                });
    }

    @Test
    void defaultLocalPathIsResolvedAgainstWorkingDirectory() {
        StorageProperties properties = new StorageProperties();
        LocalFileStorage defaultStorage = new LocalFileStorage(properties);

        assertThat(defaultStorage.getRoot().isAbsolute()).isTrue();
        assertThat(defaultStorage.getRoot()).isEqualTo(Path.of("data/documents").toAbsolutePath().normalize());
    }

    private static String expectedDatePrefix() {
        LocalDate today = LocalDate.now();
        return String.format("%04d/%02d/%02d/", today.getYear(), today.getMonthValue(), today.getDayOfMonth());
    }
}
