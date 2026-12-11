package com.zhiyuan.kb.storage;

import java.io.InputStream;

public interface FileStorage {
    String store(InputStream in, String originalName, long sizeBytes, String contentType);
    InputStream open(String key);   // 调用方负责关闭
    void delete(String key);        // 对象不存在时静默成功
}
