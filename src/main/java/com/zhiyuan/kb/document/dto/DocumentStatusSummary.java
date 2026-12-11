package com.zhiyuan.kb.document.dto;

import java.util.Map;

/**
 * 文档处理状态汇总，用于前端任务看板与运维排查。
 *
 * @param total    文档总数
 * @param byStatus 各状态文档数（按固定顺序：UPLOADED、PARSING、CHUNKED、EMBEDDED、FAILED）
 */
public record DocumentStatusSummary(long total, Map<String, Long> byStatus) {
}
