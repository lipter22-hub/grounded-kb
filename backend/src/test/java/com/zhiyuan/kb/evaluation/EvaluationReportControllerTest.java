package com.zhiyuan.kb.evaluation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 评测报告接口测试：用临时报告文件验证读写；外部文件缺失时验证回退到 classpath 报告。
 */
@WebMvcTest(controllers = EvaluationReportController.class,
        excludeFilters = @org.springframework.context.annotation.ComponentScan.Filter(
                type = org.springframework.context.annotation.FilterType.ASSIGNABLE_TYPE,
                classes = com.zhiyuan.kb.common.ratelimit.RateLimitFilter.class))
@TestPropertySource(properties = "app.evaluation.report-path=target/test-eval-report.json")
class EvaluationReportControllerTest {

    private static final Path REPORT_PATH = Path.of("target", "test-eval-report.json");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(REPORT_PATH.getParent());
        Files.writeString(REPORT_PATH,
                "{\"questionCount\":25,\"answerableCount\":20,\"refusalCount\":5}",
                StandardCharsets.UTF_8);
    }

    @AfterEach
    void tearDown() throws Exception {
        Files.deleteIfExists(REPORT_PATH);
    }

    @Test
    void report_returnsJsonContent() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/evaluation/report"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        assertThat(body.path("data").path("questionCount").asInt()).isEqualTo(25);
        assertThat(body.path("data").path("answerableCount").asInt()).isEqualTo(20);
    }

    @Test
    void report_missingExternalFile_fallsBackToClasspathReport() throws Exception {
        Files.deleteIfExists(REPORT_PATH);
        MvcResult result = mockMvc.perform(get("/api/evaluation/report"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        // pom 会把 backend/eval/report.json 复制进 classpath，外部文件缺失时应回退到它
        assertThat(body.path("data").path("questionCount").asInt()).isGreaterThan(0);
    }
}
