package com.zhiyuan.kb.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.common.api.ApiResponse;
import com.zhiyuan.kb.common.exception.BusinessException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 评测报告只读接口：读取评测测试产出的 eval/report.json，供前端「评测报告」页展示。
 *
 * <p>报告由 `mvn test -Dtest=EvaluationTest -Deval.enabled=true` 生成（真实 Embedding/Rerank/LLM）；
 * 未生成时返回 404 并提示命令，前端据此展示引导文案。</p>
 */
@RestController
@RequestMapping("/api/evaluation")
public class EvaluationReportController {

    private static final Logger log = LoggerFactory.getLogger(EvaluationReportController.class);

    private final ObjectMapper objectMapper;
    private final Path reportPath;

    public EvaluationReportController(ObjectMapper objectMapper,
                                      @Value("${app.evaluation.report-path:eval/report.json}") String reportPath) {
        this.objectMapper = objectMapper;
        this.reportPath = Path.of(reportPath);
    }

    /**
     * 获取评测报告 JSON。
     *
     * @return 报告内容（生成时间、三组策略指标、端到端问答指标、逐题排名）
     */
    @GetMapping("/report")
    public ApiResponse<JsonNode> report() {
        if (!Files.isRegularFile(reportPath)) {
            throw new BusinessException(HttpStatus.NOT_FOUND,
                    "评测报告尚未生成，请在 backend 目录执行 mvn test -Dtest=EvaluationTest -Deval.enabled=true");
        }
        try {
            return ApiResponse.success(objectMapper.readTree(reportPath.toFile()));
        } catch (IOException e) {
            log.error("读取评测报告失败 path={}", reportPath, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "评测报告读取失败");
        }
    }
}
