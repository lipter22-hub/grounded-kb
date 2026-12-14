package com.zhiyuan.kb.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * 存储条件装配测试：验证 app.storage.type 默认/oss/local 三种取值下 LocalFileStorage 的注册情况与
 * StorageProperties 绑定。
 */
class StorageConfigTest {

    @TempDir
    Path tempDir;

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(StorageConfig.class, LocalFileStorage.class);

    @Test
    void localTypeRegistersLocalFileStorage() {
        runner.withPropertyValues(
                        "app.storage.type=local",
                        "app.storage.local-path=" + tempDir)
                .run(context -> {
                    assertThat(context).hasSingleBean(LocalFileStorage.class);
                    assertThat(context).hasSingleBean(FileStorage.class);
                    LocalFileStorage bean = context.getBean(LocalFileStorage.class);
                    assertThat(bean.getRoot()).isEqualTo(tempDir.toAbsolutePath().normalize());
                });
    }

    @Test
    void defaultPropertiesUseOssTypeAndDefaultLocalPath() {
        runner.run(context -> {
            assertThat(context).doesNotHaveBean(LocalFileStorage.class);
            assertThat(context).hasSingleBean(StorageProperties.class);
            StorageProperties properties = context.getBean(StorageProperties.class);
            assertThat(properties.getType()).isEqualTo("oss");
            assertThat(properties.getLocalPath()).isEqualTo("data/documents");
        });
    }

    @Test
    void ossTypeDoesNotRegisterLocalFileStorage() {
        runner.withPropertyValues("app.storage.type=oss")
                .run(context -> assertThat(context).doesNotHaveBean(LocalFileStorage.class));
    }

    @Test
    void localPathBindsFromConfiguration() {
        runner.withPropertyValues("app.storage.local-path=/tmp/kb-docs")
                .run(context -> {
                    StorageProperties properties = context.getBean(StorageProperties.class);
                    assertThat(properties.getLocalPath()).isEqualTo("/tmp/kb-docs");
                    assertThat(properties.getType()).isEqualTo("oss");
                });
    }
}
