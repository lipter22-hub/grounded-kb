package com.zhiyuan.kb.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.common.api.ApiResponse;
import com.zhiyuan.kb.common.exception.BusinessException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 评测报告只读接口：读取评测测试产出的 eval/report.json，供前端「评测报告」页展示。
 *
 * <p>报告由 {@code mvn test -Dtest=EvaluationTest -Deval.enabled=true} 生成（真实 Embedding/Rerank/LLM）。
 * 路径由 {@code app.evaluation.report-path} 指定：默认相对 backend/ 工作目录的 eval/report.json；
 * 打成 jar 部署时可用环境变量 {@code EVAL_REPORT_PATH} 指到绝对路径，或配置 {@code classpath:}
 * 前缀读取打包进 classpath 的报告——不再隐式依赖进程工作目录。</p>
 */
@RestController
@RequestMapping("/api/evaluation")
public class EvaluationReportController {

    private static final Logger log = LoggerFactory.getLogger(EvaluationReportController.class);

    private static final String CLASSPATH_PREFIX = "classpath:";

    /** 文件路径不存在时的保底位置：Maven 构建会把 eval/report.json 复制进 classpath。 */
    private static final String FALLBACK_CLASSPATH_REPORT = "eval/report.json";

    private final ObjectMapper objectMapper;
    private final String reportLocation;

    public EvaluationReportController(ObjectMapper objectMapper,
                                      @Value("${app.evaluation.report-path:eval/report.json}") String reportLocation) {
        this.objectMapper = objectMapper;
        this.reportLocation = reportLocation;
    }

    /**
     * 获取评测报告 JSON。
     *
     * @return 报告内容（生成时间、三组策略指标、端到端问答指标、逐题排名）
     */
    @GetMapping("/report")
    public ApiResponse<JsonNode> report() {
        if (reportLocation.startsWith(CLASSPATH_PREFIX)) {
            return readFromClasspath(reportLocation.substring(CLASSPATH_PREFIX.length()));
        }
        Path path = Path.of(reportLocation);
        if (!Files.isRegularFile(path)) {
            // 打成 jar 在其它目录运行时，工作目录下通常没有 eval/ → 回退到打包进 classpath 的报告
            return readFromClasspath(FALLBACK_CLASSPATH_REPORT);
        }
        try {
            return ApiResponse.success(objectMapper.readTree(path.toFile()));
        } catch (IOException e) {
            log.error("读取评测报告失败 path={}", path, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "评测报告读取失败");
        }
    }

    private ApiResponse<JsonNode> readFromClasspath(String location) {
        ClassPathResource resource = new ClassPathResource(location);
        if (!resource.exists()) {
            throw notGenerated();
        }
        try (InputStream in = resource.getInputStream()) {
            return ApiResponse.success(objectMapper.readTree(in));
        } catch (IOException e) {
            log.error("读取 classpath 评测报告失败 location={}", location, e);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "评测报告读取失败");
        }
    }

    private static BusinessException notGenerated() {
        return new BusinessException(HttpStatus.NOT_FOUND,
                "评测报告尚未生成，请在 backend 目录执行 mvn test -Dtest=EvaluationTest -Deval.enabled=true");
    }
}
