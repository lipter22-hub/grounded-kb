package com.zhiyuan.kb.chat;

/**
 * 一条引用来源：与回答中的 {@code [n]} 编号一一对应。
 *
 * @param index        引用编号（从 1 开始，对应回答里的 [n]）
 * @param chunkId      切块 ID
 * @param documentId   文档 ID
 * @param documentName 原始文件名
 * @param chunkIndex   文档内切块序号
 * @param heading      切块所属标题（可能为空串）
 * @param content      切块原文（用于「查看原文」面板）
 */
public record ChatCitation(int index,
                           Long chunkId,
                           Long documentId,
                           String documentName,
                           Integer chunkIndex,
                           String heading,
                           String content) {
}
