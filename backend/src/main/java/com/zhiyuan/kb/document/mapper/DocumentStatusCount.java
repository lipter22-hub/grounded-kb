package com.zhiyuan.kb.document.mapper;

/**
 * 「文档状态 → 数量」查询结果行，用于任务看板汇总（GROUP BY 聚合，不在内存里拉全表）。
 */
public class DocumentStatusCount {

    private String status;
    private Long amount;

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getAmount() {
        return amount;
    }

    public void setAmount(Long amount) {
        this.amount = amount;
    }
}
