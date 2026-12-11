package com.zhiyuan.kb.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.chat.ChatResponse;
import com.zhiyuan.kb.chat.ChatService;
import com.zhiyuan.kb.config.ChatProperties;
import com.zhiyuan.kb.config.EmbeddingProperties;
import com.zhiyuan.kb.config.RerankProperties;
import com.zhiyuan.kb.document.DocumentStatus;
import com.zhiyuan.kb.document.dto.DocumentResponse;
import com.zhiyuan.kb.document.dto.DocumentUploadResponse;
import com.zhiyuan.kb.document.service.DocumentService;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.rerank.RerankService;
import com.zhiyuan.kb.rerank.RerankedChunk;
import com.zhiyuan.kb.retrieval.KeywordRetriever;
import com.zhiyuan.kb.retrieval.RrfFuser;
import com.zhiyuan.kb.retrieval.VectorRetriever;
import com.zhiyuan.kb.retrieval.model.FusedChunk;
import com.zhiyuan.kb.retrieval.model.RetrievedChunk;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Day 6 评测执行器：真实模型 + 真实 PostgreSQL(pgvector) 环境，对同一批评测集跑三组策略并输出报告。
 *
 * <p>默认不运行（避免单元测试访问外部模型）；显式开启：</p>
 * <pre>
 * mvn -B -ntp -Dtest=EvaluationTest -Deval.enabled=true test
 * </pre>
 * <p>需要环境变量 DASHSCOPE_API_KEY，且 Docker 可用（Testcontainers）。</p>
 * <p>产出：eval/report.md（提交到仓库）、eval/report.json（前端评测页数据源）、
 * target/eval/details.json（原始明细）。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.oss.enabled=false",
        "app.embedding.enabled=true",
        "app.rerank.enabled=true",
        "app.chat.enabled=true",
        "app.chat.min-score=0.2",
        "app.chat.top-k=5",
        "app.chat.retrieval-candidates=20"})
@EnabledIfSystemProperty(named = "eval.enabled", matches = "true")
class EvaluationTest {

    /** 每路召回的候选深度。 */
    private static final int CANDIDATES = 20;
    /** Rerank 的候选深度。 */
    private static final int RERANK_CANDIDATES = 20;
    /** 问答引用条数。 */
    private static final int EVAL_TOP_K = 5;
    /** 检索指标统计深度（Recall@10/MRR@10）。 */
    private static final int EVAL_DEPTH = 10;

    private static final Path QUESTIONS_PATH = Path.of("eval", "questions.jsonl");
    private static final Path SAMPLES_DIR = Path.of("samples");
    private static final Path REPORT_PATH = Path.of("eval", "report.md");
    private static final Path REPORT_JSON_PATH = Path.of("eval", "report.json");
    private static final Path DETAILS_PATH = Path.of("target", "eval", "details.json");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private DocumentService documentService;

    @Autowired
    private EmbeddingClient embeddingClient;

    @Autowired
    private VectorRetriever vectorRetriever;

    @Autowired
    private KeywordRetriever keywordRetriever;

    @Autowired
    private RrfFuser rrfFuser;

    @Autowired
    private RerankService rerankService;

    @Autowired
    private ChatService chatService;

    @Autowired
    private EmbeddingProperties embeddingProperties;

    @Autowired
    private RerankProperties rerankProperties;

    @Autowired
    private ChatProperties chatProperties;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void runEvaluation() throws Exception {
        assertThat(QUESTIONS_PATH).exists();
        assertThat(SAMPLES_DIR).exists();

        List<EvalQuestion> questions = loadQuestions();
        assertThat(questions).isNotEmpty();

        uploadSamples();
        long startedAt = System.currentTimeMillis();

        List<EvalResult> results = new ArrayList<>(questions.size());
        for (int i = 0; i < questions.size(); i++) {
            EvalQuestion question = questions.get(i);
            System.out.printf("[eval] %d/%d %s%n", i + 1, questions.size(), question.question());
            results.add(evaluate(question));
        }
        long elapsedMillis = System.currentTimeMillis() - startedAt;

        Report report = aggregate(questions, results, elapsedMillis);
        writeReport(report);
        writeJsonReport(report, results);
        writeDetails(report, results);

        System.out.println();
        System.out.println("===== 评测结果 =====");
        System.out.printf("纯向量      Recall@5=%.3f Recall@10=%.3f MRR@10=%.3f%n",
                report.pureVector().recall5(), report.pureVector().recall10(), report.pureVector().mrr());
        System.out.printf("向量+BM25   Recall@5=%.3f Recall@10=%.3f MRR@10=%.3f%n",
                report.hybrid().recall5(), report.hybrid().recall10(), report.hybrid().mrr());
        System.out.printf("+Rerank     Recall@5=%.3f Recall@10=%.3f MRR@10=%.3f%n",
                report.rerank().recall5(), report.rerank().recall10(), report.rerank().mrr());
        System.out.printf("拒答正确率=%.3f 引用准确率=%.3f P95=%dms 总耗时=%ds%n",
                report.refusalAccuracy(), report.citationAccuracy(),
                report.p95LatencyMs(), elapsedMillis / 1000);
        System.out.println("报告已写入 " + REPORT_PATH.toAbsolutePath());

        assertThat(report.pureVector().recall5()).isBetween(0.0, 1.0);
        assertThat(report.citationAccuracy()).isBetween(0.0, 1.0);
        assertThat(Files.exists(REPORT_PATH)).isTrue();
    }

    // ------------------------------------------------------------ 单题评测

    private EvalResult evaluate(EvalQuestion question) {
        float[] queryVector = embeddingClient.embedAll(List.of(question.question())).get(0);
        List<RetrievedChunk> vectorHits = vectorRetriever.retrieve(queryVector, CANDIDATES);
        List<RetrievedChunk> keywordHits = keywordRetriever.retrieve(question.question(), CANDIDATES);

        List<ChunkRef> pureVector = toRefs(vectorHits, EVAL_DEPTH);
        List<FusedChunk> fused = rrfFuser.fuse(vectorHits, keywordHits, EVAL_DEPTH);
        List<ChunkRef> hybrid = fused.stream().map(EvaluationTest::toRef).toList();
        List<FusedChunk> rerankCandidates = rrfFuser.fuse(vectorHits, keywordHits, RERANK_CANDIDATES);
        List<RerankedChunk> reranked = rerankService.rerank(question.question(), rerankCandidates, EVAL_DEPTH);
        List<ChunkRef> rerankTop = reranked.stream().map(ranked -> toRef(ranked.getChunk())).toList();

        int rankA = firstRelevantRank(pureVector, question);
        int rankB = firstRelevantRank(hybrid, question);
        int rankC = firstRelevantRank(rerankTop, question);

        ChatResponse chat = chatService.ask(question.question(), EVAL_TOP_K);
        return new EvalResult(question, rankA, rankB, rankC, chat);
    }

    // ------------------------------------------------------------ 聚合与报告

    private Report aggregate(List<EvalQuestion> questions, List<EvalResult> results, long elapsedMillis) {
        List<EvalResult> answerable = results.stream()
                .filter(result -> !result.question().shouldRefuse())
                .toList();
        StrategyMetrics pureVector = metrics(answerable, EvalResult::rankPureVector);
        StrategyMetrics hybrid = metrics(answerable, EvalResult::rankHybrid);
        StrategyMetrics rerank = metrics(answerable, EvalResult::rankRerank);

        int refusalCorrect = 0;
        for (EvalResult result : results) {
            if (result.chat().refused() == result.question().shouldRefuse()) {
                refusalCorrect++;
            }
        }
        double refusalAccuracy = results.isEmpty() ? 0.0 : (double) refusalCorrect / results.size();

        long relevantCitations = 0;
        long totalCitations = 0;
        int answeredCount = 0;
        int answersWithCitation = 0;
        for (EvalResult result : answerable) {
            if (result.chat().refused()) {
                continue;
            }
            answeredCount++;
            Map<Integer, ChatCitation> citationByIndex = new LinkedHashMap<>();
            for (ChatCitation citation : result.chat().citations()) {
                citationByIndex.put(citation.index(), citation);
            }
            List<Integer> citedIndexes = extractCitationIndexes(result.chat().answer());
            if (!citedIndexes.isEmpty()) {
                answersWithCitation++;
            }
            for (Integer citedIndex : citedIndexes) {
                ChatCitation citation = citationByIndex.get(citedIndex);
                if (citation == null) {
                    continue;
                }
                totalCitations++;
                if (isRelevantCitation(citation, result.question())) {
                    relevantCitations++;
                }
            }
        }
        double citationAccuracy = totalCitations == 0 ? 0.0 : (double) relevantCitations / totalCitations;

        int p95 = percentile95(results.stream().mapToLong(result -> result.chat().latencyMs()).toArray());
        return new Report(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(LocalDateTime.now()),
                questions.size(),
                (int) questions.stream().filter(q -> !q.shouldRefuse()).count(),
                (int) questions.stream().filter(EvalQuestion::shouldRefuse).count(),
                embeddingProperties.getModel(),
                rerankProperties.getModel(),
                chatProperties.getModel(),
                pureVector, hybrid, rerank,
                refusalCorrect, refusalAccuracy,
                relevantCitations, totalCitations, citationAccuracy,
                answeredCount, answersWithCitation, p95, elapsedMillis, results);
    }

    private void writeReport(Report report) throws IOException {
        StringBuilder markdown = new StringBuilder();
        markdown.append("# 评测报告（自动生成）\n\n");
        markdown.append("- 生成时间：").append(report.generatedAt()).append('\n');
        markdown.append("- 评测集：`eval/questions.jsonl`，共 ").append(report.totalQuestions())
                .append(" 条（").append(report.answerableQuestions()).append(" 条可回答 + ")
                .append(report.refuseQuestions()).append(" 条应拒答）\n");
        markdown.append("- 样例文档：`samples/product-guide.md`、`samples/architecture.md`、`samples/evaluation.md`，"
                + "另含 3 篇干扰文档 `samples/legacy-v0.md`、`samples/competitor-note.md`、`samples/team-meeting.md`\n");
        markdown.append("- 模型：Embedding `").append(report.embeddingModel())
                .append("` / Rerank `").append(report.rerankModel())
                .append("` / LLM `").append(report.llmModel()).append("`\n");
        markdown.append("- 参数：每路候选 ").append(CANDIDATES).append("，RRF k=")
                .append(RrfFuser.DEFAULT_K).append("，topK=").append(EVAL_TOP_K)
                .append("，评测总耗时 ").append(report.elapsedMillis() / 1000).append("s\n\n");

        markdown.append("## 检索指标\n\n");
        markdown.append("> 统计范围：").append(report.answerableQuestions())
                .append(" 条可回答题；按「首个相关切块」计算（相关 = 文档名匹配且内容包含标准答案关键词）。\n\n");
        markdown.append("| 策略 | Recall@5 | Recall@10 | MRR@10 |\n");
        markdown.append("|---|---|---|---|\n");
        appendStrategyRow(markdown, "A 纯向量召回", report.pureVector());
        appendStrategyRow(markdown, "B 向量 + BM25（RRF）", report.hybrid());
        appendStrategyRow(markdown, "C 向量 + BM25 + Rerank", report.rerank());

        markdown.append("\n## 端到端问答（策略 C）\n\n");
        markdown.append("| 指标 | 结果 |\n|---|---|\n");
        markdown.append("| 拒答正确率 | ").append(report.refusalCorrect()).append('/')
                .append(report.totalQuestions()).append("（")
                .append(percent(report.refusalAccuracy())).append("） |\n");
        markdown.append("| 引用准确率（答案中 `[n]` 引用指向相关切片的比例） | ")
                .append(report.relevantCitations()).append('/')
                .append(report.totalCitations()).append("（")
                .append(percent(report.citationAccuracy())).append("） |\n");
        markdown.append("| 答案带引用比例 | ").append(report.answersWithCitation()).append('/')
                .append(report.answeredCount()).append("（")
                .append(report.answeredCount() == 0 ? "0.0%"
                        : percent((double) report.answersWithCitation() / report.answeredCount()))
                .append("） |\n");
        markdown.append("| P95 延迟 | ").append(report.p95LatencyMs()).append(" ms（n=")
                .append(report.totalQuestions()).append("） |\n");

        markdown.append("\n## 逐题明细\n\n");
        markdown.append("| id | 问题 | 应拒答 | A 首个相关 | B 首个相关 | C 首个相关 | 实际拒答 | 延迟(ms) |\n");
        markdown.append("|---|---|---|---|---|---|---|---|\n");
        for (EvalResult result : report.results()) {
            markdown.append("| ").append(result.question().id())
                    .append(" | ").append(result.question().question().replace("|", "\\|"))
                    .append(" | ").append(result.question().shouldRefuse() ? "是" : "否")
                    .append(" | ").append(rankText(result.rankPureVector()))
                    .append(" | ").append(rankText(result.rankHybrid()))
                    .append(" | ").append(rankText(result.rankRerank()))
                    .append(" | ").append(result.chat().refused() ? "是" : "否")
                    .append(" | ").append(result.chat().latencyMs())
                    .append(" |\n");
        }
        markdown.append("\n> 说明：指标为单次运行结果；评测集规模较小，数值仅供策略间横向对比，不代表线上效果。\n");

        markdown.append("\n## 引用不匹配明细（答案引用了 [n]，但该切片未命中标准关键词）\n\n");
        boolean hasMismatch = false;
        for (EvalResult result : report.results()) {
            if (result.question().shouldRefuse() || result.chat().refused()) {
                continue;
            }
            List<String> mismatches = mismatchedCitations(result);
            if (mismatches.isEmpty()) {
                continue;
            }
            hasMismatch = true;
            markdown.append("- Q").append(result.question().id()).append(' ')
                    .append(result.question().question()).append('\n');
            for (String mismatch : mismatches) {
                markdown.append("  - ").append(mismatch).append('\n');
            }
        }
        if (!hasMismatch) {
            markdown.append("- 无\n");
        }

        Files.writeString(REPORT_PATH, markdown.toString(), StandardCharsets.UTF_8);
    }

    private void writeDetails(Report report, List<EvalResult> results) throws IOException {
        Files.createDirectories(DETAILS_PATH.getParent());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("generatedAt", report.generatedAt());
        details.put("embeddingModel", report.embeddingModel());
        details.put("rerankModel", report.rerankModel());
        details.put("llmModel", report.llmModel());
        details.put("metrics", Map.of(
                "pureVector", report.pureVector(),
                "hybrid", report.hybrid(),
                "rerank", report.rerank(),
                "refusalAccuracy", report.refusalAccuracy(),
                "citationAccuracy", report.citationAccuracy(),
                "answersWithCitation", report.answersWithCitation(),
                "answeredCount", report.answeredCount(),
                "p95LatencyMs", report.p95LatencyMs()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (EvalResult result : results) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", result.question().id());
            row.put("question", result.question().question());
            row.put("shouldRefuse", result.question().shouldRefuse());
            row.put("rankPureVector", result.rankPureVector());
            row.put("rankHybrid", result.rankHybrid());
            row.put("rankRerank", result.rankRerank());
            row.put("refused", result.chat().refused());
            row.put("answer", result.chat().answer());
            row.put("citationCount", result.chat().citations().size());
            row.put("citations", citationRows(result));
            row.put("latencyMs", result.chat().latencyMs());
            rows.add(row);
        }
        details.put("questions", rows);
        Files.writeString(DETAILS_PATH, objectMapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(details), StandardCharsets.UTF_8);
    }

    /**
     * 写出前端「评测报告」页专用的 JSON（eval/report.json，随仓库提交）。
     * 结构：报告元信息 + 三组策略指标 + 端到端问答指标 + 逐题排名，字段名供 Vue 页直接使用。
     */
    private void writeJsonReport(Report report, List<EvalResult> results) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("generatedAt", report.generatedAt());
        data.put("embeddingModel", report.embeddingModel());
        data.put("rerankModel", report.rerankModel());
        data.put("llmModel", report.llmModel());
        data.put("elapsedMillis", report.elapsedMillis());

        List<String> documents = new ArrayList<>();
        try (var stream = Files.list(SAMPLES_DIR)) {
            stream.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .sorted()
                    .forEach(documents::add);
        }
        data.put("documentCount", documents.size());
        data.put("documents", documents);
        data.put("questionCount", report.totalQuestions());
        data.put("answerableCount", report.answerableQuestions());
        data.put("refusalCount", report.refuseQuestions());

        List<Map<String, Object>> strategies = new ArrayList<>();
        strategies.add(strategyJson("A", "纯向量 Top10", report.pureVector()));
        strategies.add(strategyJson("B", "向量 + BM25（RRF）Top10", report.hybrid()));
        strategies.add(strategyJson("C", "混合召回 + Rerank Top10", report.rerank()));
        data.put("strategies", strategies);

        Map<String, Object> chat = new LinkedHashMap<>();
        chat.put("refusalCorrect", report.refusalCorrect());
        chat.put("refusalTotal", report.totalQuestions());
        chat.put("refusalAccuracy", report.refusalAccuracy());
        chat.put("citationCorrect", report.relevantCitations());
        chat.put("citationTotal", report.totalCitations());
        chat.put("citationAccuracy", report.citationAccuracy());
        chat.put("answersWithCitation", report.answersWithCitation());
        chat.put("answeredCount", report.answeredCount());
        chat.put("answerableCount", report.answerableQuestions());
        chat.put("p95LatencyMs", report.p95LatencyMs());
        data.put("chat", chat);

        List<Map<String, Object>> perQuestion = new ArrayList<>();
        for (EvalResult result : results) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", result.question().id());
            row.put("type", result.question().shouldRefuse() ? "refusal" : "answerable");
            row.put("question", result.question().question());
            Map<String, Object> ranks = new LinkedHashMap<>();
            ranks.put("A", result.rankPureVector());
            ranks.put("B", result.rankHybrid());
            ranks.put("C", result.rankRerank());
            row.put("ranks", ranks);
            perQuestion.add(row);
        }
        data.put("perQuestion", perQuestion);

        Files.createDirectories(REPORT_JSON_PATH.getParent());
        Files.writeString(REPORT_JSON_PATH, objectMapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(data), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> strategyJson(String key, String name, StrategyMetrics metrics) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", key);
        row.put("name", name);
        row.put("recallAt5", metrics.recall5());
        row.put("recallAt10", metrics.recall10());
        row.put("mrrAt10", metrics.mrr());
        return row;
    }

    private static void appendStrategyRow(StringBuilder markdown, String name, StrategyMetrics metrics) {
        markdown.append("| ").append(name)
                .append(" | ").append(format(metrics.recall5()))
                .append(" | ").append(format(metrics.recall10()))
                .append(" | ").append(format(metrics.mrr()))
                .append(" |\n");
    }

    // ------------------------------------------------------------ 准备工作

    private List<EvalQuestion> loadQuestions() throws IOException {
        List<EvalQuestion> questions = new ArrayList<>();
        for (String line : Files.readAllLines(QUESTIONS_PATH, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode node = objectMapper.readTree(line);
            List<String> keywords = new ArrayList<>();
            node.path("keywords").forEach(keyword -> keywords.add(keyword.asText()));
            questions.add(new EvalQuestion(
                    node.path("id").asInt(),
                    node.path("question").asText(),
                    keywords,
                    node.path("relevant_doc").isNull() ? null : node.path("relevant_doc").asText(),
                    node.path("should_refuse").asBoolean()));
        }
        return questions;
    }

    private void uploadSamples() throws IOException {
        try (Stream<Path> files = Files.list(SAMPLES_DIR)) {
            List<Path> sampleFiles = files.filter(Files::isRegularFile).sorted().toList();
            assertThat(sampleFiles).isNotEmpty();
            for (Path sample : sampleFiles) {
                byte[] content = Files.readAllBytes(sample);
                String filename = sample.getFileName().toString();
                MockMultipartFile file = new MockMultipartFile("file", filename,
                        "text/markdown", content);
                DocumentUploadResponse response = documentService.upload(file);
                awaitEmbedded(response.id());
                System.out.println("[eval] 样例已就绪 " + filename + " → EMBEDDED");
            }
        }
    }

    private void awaitEmbedded(Long documentId) {
        long deadline = System.currentTimeMillis() + 180_000L;
        while (System.currentTimeMillis() < deadline) {
            DocumentResponse document = documentService.getDocument(documentId);
            if (DocumentStatus.EMBEDDED.equals(document.status())) {
                return;
            }
            if (DocumentStatus.FAILED.equals(document.status())) {
                throw new AssertionError("样例文档处理失败：" + document.originalName()
                        + " / " + document.errorMessage());
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待文档向量化被中断", e);
            }
        }
        throw new AssertionError("等待文档向量化超时：id=" + documentId);
    }

    // ------------------------------------------------------------ 计算辅助

    private static StrategyMetrics metrics(List<EvalResult> answerable,
                                           java.util.function.ToIntFunction<EvalResult> rankFn) {
        if (answerable.isEmpty()) {
            return new StrategyMetrics(0, 0, 0);
        }
        double recall5 = 0;
        double recall10 = 0;
        double mrr = 0;
        for (EvalResult result : answerable) {
            int rank = rankFn.applyAsInt(result);
            if (rank > 0 && rank <= 5) {
                recall5++;
            }
            if (rank > 0 && rank <= EVAL_DEPTH) {
                recall10++;
                mrr += 1.0 / rank;
            }
        }
        int n = answerable.size();
        return new StrategyMetrics(recall5 / n, recall10 / n, mrr / n);
    }

    private static int firstRelevantRank(List<ChunkRef> chunks, EvalQuestion question) {
        if (question.shouldRefuse()) {
            return 0;
        }
        for (int index = 0; index < chunks.size(); index++) {
            if (isRelevant(chunks.get(index), question)) {
                return index + 1;
            }
        }
        return 0;
    }

    private static boolean isRelevant(ChunkRef chunk, EvalQuestion question) {
        if (chunk.documentName() == null || !chunk.documentName().equals(question.relevantDoc())) {
            return false;
        }
        return question.keywords().stream().anyMatch(keyword -> chunk.content().contains(keyword));
    }

    private static boolean isRelevantCitation(ChatCitation citation, EvalQuestion question) {
        if (citation.documentName() == null || !citation.documentName().equals(question.relevantDoc())) {
            return false;
        }
        return question.keywords().stream().anyMatch(keyword -> citation.content().contains(keyword));
    }

    /** 把一道题的引用整理成可读明细（写入 details.json，也供报告的问题分析使用）。 */
    private static List<Map<String, Object>> citationRows(EvalResult result) {
        List<Integer> citedIndexes = extractCitationIndexes(result.chat().answer());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ChatCitation citation : result.chat().citations()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", citation.index());
            row.put("documentName", citation.documentName());
            row.put("chunkIndex", citation.chunkIndex());
            row.put("heading", citation.heading());
            row.put("cited", citedIndexes.contains(citation.index()));
            row.put("relatedByKeyword", isRelevantCitation(citation, result.question()));
            rows.add(row);
        }
        return rows;
    }

    /** 答案中引用了、但未命中标准关键词的切片（用于人工排查引用准确性）。 */
    private static List<String> mismatchedCitations(EvalResult result) {
        List<Integer> citedIndexes = extractCitationIndexes(result.chat().answer());
        List<String> mismatches = new ArrayList<>();
        for (ChatCitation citation : result.chat().citations()) {
            if (!citedIndexes.contains(citation.index()) || isRelevantCitation(citation, result.question())) {
                continue;
            }
            mismatches.add("[" + citation.index() + "] " + citation.documentName()
                    + " #" + citation.chunkIndex() + " " + safe(citation.heading())
                    + "：「" + abbreviate(citation.content(), 70) + "」");
        }
        return mismatches;
    }

    private static String abbreviate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String normalized = text.replaceAll("\\s+", " ").trim();
        return normalized.length() <= maxChars ? normalized : normalized.substring(0, maxChars) + "…";
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private static List<ChunkRef> toRefs(List<RetrievedChunk> chunks, int depth) {
        return chunks.stream().limit(depth).map(EvaluationTest::toRef).toList();
    }

    private static ChunkRef toRef(RetrievedChunk chunk) {
        return new ChunkRef(chunk.getChunkId(), chunk.getDocumentName(),
                chunk.getContent(), chunk.getChunkIndex());
    }

    private static ChunkRef toRef(FusedChunk chunk) {
        return new ChunkRef(chunk.getChunkId(), chunk.getDocumentName(),
                chunk.getContent(), chunk.getChunkIndex());
    }

    private static final java.util.regex.Pattern CITATION_PATTERN =
            java.util.regex.Pattern.compile("\\[(\\d{1,2})\\]");

    private static List<Integer> extractCitationIndexes(String answer) {
        if (answer == null || answer.isBlank()) {
            return List.of();
        }
        List<Integer> indexes = new ArrayList<>();
        java.util.regex.Matcher matcher = CITATION_PATTERN.matcher(answer);
        while (matcher.find()) {
            indexes.add(Integer.parseInt(matcher.group(1)));
        }
        return indexes;
    }

    private static int percentile95(long[] samples) {
        if (samples.length == 0) {
            return 0;
        }
        long[] sorted = samples.clone();
        Arrays.sort(sorted);
        int index = (int) Math.ceil(0.95 * sorted.length) - 1;
        return (int) sorted[Math.max(0, Math.min(sorted.length - 1, index))];
    }

    private static String percent(double value) {
        return String.format(Locale.ROOT, "%.1f%%", value * 100);
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    private static String rankText(int rank) {
        return rank <= 0 ? "-" : String.valueOf(rank);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------ 数据结构

    record EvalQuestion(int id, String question, List<String> keywords, String relevantDoc,
                        boolean shouldRefuse) {
    }

    record ChunkRef(long chunkId, String documentName, String content, int chunkIndex) {
    }

    record EvalResult(EvalQuestion question, int rankPureVector, int rankHybrid, int rankRerank,
                      ChatResponse chat) {
    }

    record StrategyMetrics(double recall5, double recall10, double mrr) {
    }

    record Report(String generatedAt, int totalQuestions, int answerableQuestions,
                  int refuseQuestions, String embeddingModel, String rerankModel, String llmModel,
                  StrategyMetrics pureVector, StrategyMetrics hybrid, StrategyMetrics rerank,
                  int refusalCorrect, double refusalAccuracy,
                  long relevantCitations, long totalCitations, double citationAccuracy,
                  int answeredCount, int answersWithCitation,
                  int p95LatencyMs, long elapsedMillis, List<EvalResult> results) {
    }

    /** 内存版 FileStorage：评测不访问真实 OSS。 */
    @TestConfiguration
    static class TestDoublesConfig {

        @Bean
        @Primary
        FileStorage inMemoryFileStorage() {
            return new InMemoryFileStorage();
        }
    }

    static final class InMemoryFileStorage implements FileStorage {

        private final Map<String, byte[]> objects = new ConcurrentHashMap<>();

        @Override
        public String store(InputStream in, String originalName, long sizeBytes, String contentType) {
            String extension = extensionOf(originalName);
            String key = "documents/" + UUID.randomUUID() + (extension.isEmpty() ? "" : "." + extension);
            try (in) {
                objects.put(key, in.readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return key;
        }

        @Override
        public InputStream open(String key) {
            byte[] data = objects.get(key);
            if (data == null) {
                throw new IllegalStateException("对象不存在: " + key);
            }
            return new java.io.ByteArrayInputStream(data);
        }

        @Override
        public void delete(String key) {
            objects.remove(key);
        }

        private static String extensionOf(String fileName) {
            int dot = fileName.lastIndexOf('.');
            if (dot < 0 || dot == fileName.length() - 1) {
                return "";
            }
            return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        }
    }
}
