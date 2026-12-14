package com.zhiyuan.kb.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 文件存储配置，对应 application.yml 的 app.storage 节点。
 *
 * <p>{@code type=oss}（默认）使用阿里云 OSS；{@code type=local} 使用本地磁盘（Docker 内无 OSS
 * 依赖时由 docker-compose 通过 {@code STORAGE_TYPE=local}、{@code OSS_ENABLED=false} 开启）。</p>
 */
@ConfigurationProperties(prefix = "app.storage")
public class StorageProperties {

    /** 存储类型：oss（默认）或 local。 */
    private String type = "oss";

    /** 本地存储根目录（仅 type=local 生效），相对路径相对于进程工作目录。 */
    private String localPath = "data/documents";

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getLocalPath() {
        return localPath;
    }

    public void setLocalPath(String localPath) {
        this.localPath = localPath;
    }
}
