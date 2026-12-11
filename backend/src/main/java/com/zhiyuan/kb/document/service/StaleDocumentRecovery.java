package com.zhiyuan.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiyuan.kb.document.DocumentStatus;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import java.time.OffsetDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时恢复中断任务：应用重启会丢失异步线程池里的排队/处理中任务。
 *
 * <p>启动完成后把 UPLOADED（排队中）、PARSING（解析中）、CHUNKED（向量化中）的文档
 * 统一标记为 FAILED，并写入可读原因；用户可以调用 POST /api/documents/{id}/parse 重新解析。</p>
 */
@Component
public class StaleDocumentRecovery implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StaleDocumentRecovery.class);

    /** 启动时视为「被中断」的状态。 */
    static final List<String> STALE_STATUSES = List.of(
            DocumentStatus.UPLOADED, DocumentStatus.PARSING, DocumentStatus.CHUNKED);

    /** 中断原因文案（前端可直接展示）。 */
    public static final String RECOVERY_MESSAGE = "服务重启导致处理中断，请手动重新解析";

    private final DocumentMapper documentMapper;

    public StaleDocumentRecovery(DocumentMapper documentMapper) {
        this.documentMapper = documentMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        recover();
    }

    /**
     * 执行一次恢复（幂等：状态已为 FAILED/EMBEDDED 的文档不会被改动）。
     *
     * @return 被标记为 FAILED 的文档数
     */
    public int recover() {
        int updated = documentMapper.update(null, Wrappers.<DocumentEntity>lambdaUpdate()
                .in(DocumentEntity::getStatus, STALE_STATUSES)
                .set(DocumentEntity::getStatus, DocumentStatus.FAILED)
                .set(DocumentEntity::getErrorMessage, RECOVERY_MESSAGE)
                .set(DocumentEntity::getUpdatedAt, OffsetDateTime.now()));
        if (updated > 0) {
            log.warn("启动恢复：{} 个被中断的文档任务已标记为 FAILED", updated);
        }
        return updated;
    }
}
