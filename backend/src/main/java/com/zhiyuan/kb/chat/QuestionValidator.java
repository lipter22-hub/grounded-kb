package com.zhiyuan.kb.chat;

import com.zhiyuan.kb.common.exception.BusinessException;
import org.springframework.http.HttpStatus;

/**
 * 问题参数校验规则：同步问答、流式问答与 Agent 模式共用同一套规则与异常文案。
 *
 * <p>空问题/超长问题统一抛 {@link BusinessException}（400），由全局异常处理器转换成统一响应。</p>
 */
public final class QuestionValidator {

    /** 问题最大长度（超过直接 400，防止超长问题拖垮检索/大模型）。 */
    public static final int MAX_QUESTION_LENGTH = 500;

    private QuestionValidator() {
    }

    /**
     * 校验问题是否为空或过长，返回 trim 后的问题。
     *
     * @param rawQuestion 用户原始问题
     * @return trim 后的问题
     * @throws BusinessException 空问题/超长问题 → 400
     */
    public static String validate(String rawQuestion) {
        String question = rawQuestion == null ? "" : rawQuestion.trim();
        if (question.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "问题不能为空");
        }
        if (question.length() > MAX_QUESTION_LENGTH) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "问题过长（最多 " + MAX_QUESTION_LENGTH + " 字）");
        }
        return question;
    }
}
