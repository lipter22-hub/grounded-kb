package com.zhiyuan.kb.document.chunk;

import com.zhiyuan.kb.document.parser.ParsedBlock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 切块器：把解析出来的「段落块」加工成「检索块」。
 *
 * <p><b>为什么需要它？</b></p>
 * <p>解析器输出的 {@link ParsedBlock} 是"原文一段"，长短极不均匀：
 * PDF 一页可能 2000 字（超过模型上下文，检索时噪声大），Word 一段可能只有 20 字（信息量太小、单独检索没意义）。
 * 所以这里统一切成「约 maxChars 字、相邻块重叠 overlapChars 字、优先在句末标点处断开」的检索单元。</p>
 *
 * <p><b>处理分两步：</b></p>
 * <ol>
 *   <li><b>合并</b>：heading 和 page 相同的连续段落先拼成一段长文本
 *       （结构相同才合并，保证块的页码/标题元数据准确，也避免一个标题被拆成一堆碎片）；</li>
 *   <li><b>切分</b>：对每段长文本做滑动窗口切分，窗口末尾优先回退到最近的句号/问号/分号/换行处，
 *       保证不把一句话切成两半；下一块从前一块结尾往前 overlapChars 字处开始，保留上下文。</li>
 * </ol>
 *
 * <p><b>参数从哪来？</b></p>
 * <p>三个数字都来自 {@code application.yml} 的 {@code app.chunk} 节点，
 * 由构造器上的 {@link Value} 绑定；调参（比如 300 字/800 字）只改配置，不改代码。</p>
 *
 * <p><b>谁调用它？</b></p>
 * <p>{@code DocumentProcessingService#parseAndPersist}：解析器产出 {@link ParsedBlock} 后，
 * 调 {@link #split(List)} 得到 {@link ChunkDraft}，再写入 {@code document_chunk} 表并做向量化。</p>
 *
 * @author zhiyuan
 */
@Component
public class ChunkSplitter {

    private static final Logger log = LoggerFactory.getLogger(ChunkSplitter.class);

    /** 合并同节段落时的分隔符（保留换行，让文本块之间不粘连）。 */
    private static final String JOIN_SEPARATOR = "\n";

    /**
     * 句末标点集合：中文句号/叹号/问号/分号 + 英文对应符号 + 换行。
     * 切块时优先在这些字符之后断开，避免把一句话切成两半。
     */
    private static final String SENTENCE_ENDINGS = "。！？!?；;.\n";

    /**
     * 一个检索块的最大字符数（默认 500，配置项 {@code app.chunk.max-chars}）。
     * 太大：上下文稀释、检索命中但答案缺重点；太小：语义残缺、引用碎片化。
     */
    private final int maxChars;

    /**
     * 相邻两个块的重叠字符数（默认 50，配置项 {@code app.chunk.overlap-chars}）。
     * 作用：一句话可能正好横跨切点，重叠能让它完整出现在前后两块中，检索不丢上下文。
     */
    private final int overlapChars;

    /**
     * 一个检索块的最小字符数（默认 30，配置项 {@code app.chunk.min-chars}）。
     * 两个用途：① 句末回退的下限——太短就不值得切；② 尾部碎块阈值——最后一块不足这个长度就并回上一块。
     */
    private final int minChars;

    /** token 估算器：把块文本估算成 token 数，写入 {@code document_chunk.token_count}。 */
    private final TokenEstimator tokenEstimator;

    /**
     * 构造器注入四个依赖。
     *
     * <p>注意：{@code @Value} 标在<b>构造器参数</b>上，由 Spring 启动时把 yml 里的数字绑定进来；
     * 字段本身不需要注解（把 {@code @Value} 直接标在字段上属于字段注入，单元测试就无法
     * {@code new ChunkSplitter(500, 50, 30, estimator)} 了，所以这里选择构造器注入）。</p>
     *
     * @param maxChars        每块最大字符数，必须大于 0
     * @param overlapChars    相邻块重叠字符数，必须 >= 0 且 < maxChars（否则窗口无法前进）
     * @param minChars        每块最小字符数，必须在 0 到 maxChars 之间
     * @param tokenEstimator  token 估算器
     */
    public ChunkSplitter(@Value("${app.chunk.max-chars:500}") int maxChars,
                         @Value("${app.chunk.overlap-chars:50}") int overlapChars,
                         @Value("${app.chunk.min-chars:30}") int minChars,
                         TokenEstimator tokenEstimator) {
        // 启动时就校验参数：配置写错立刻启动失败，而不是运行到一半切出怪块
        if (maxChars <= 0) {
            throw new IllegalArgumentException("app.chunk.max-chars 必须大于 0");
        }
        if (overlapChars < 0 || overlapChars >= maxChars) {
            throw new IllegalArgumentException("app.chunk.overlap-chars 必须 >= 0 且小于 max-chars");
        }
        if (minChars < 0 || minChars > maxChars) {
            throw new IllegalArgumentException("app.chunk.min-chars 必须在 0 到 max-chars 之间");
        }
        this.maxChars = maxChars;
        this.overlapChars = overlapChars;
        this.minChars = minChars;
        this.tokenEstimator = tokenEstimator;
    }

    /**
     * 把解析结果切成检索块（对外唯一入口）。
     *
     * <p>流程：按 (page, heading) 分组 → 每组合并成长文本 → 滑动窗口切分 → 尾部碎块合并。</p>
     *
     * @param blocks 解析器输出的段落块，可为 null/空
     * @return 切好的块；没有有效内容时返回空列表
     */
    public List<ChunkDraft> split(List<ParsedBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }
        List<ChunkDraft> chunks = new ArrayList<>();
        // segment = 当前正在累积的"同一节"段落（page 和 heading 都相同）
        List<ParsedBlock> segment = new ArrayList<>();
        for (ParsedBlock block : blocks) {
            if (block == null || block.text() == null || block.text().isBlank()) {
                continue; // 防御：解析器理论上已过滤空块，这里再兜一层
            }
            // 关键：heading/page 变了 = 换了一节，先把上一节切完，再开始新的一节
            if (!segment.isEmpty() && !sameSection(segment.get(0), block)) {
                chunks.addAll(splitSection(join(segment), segment.get(0)));
                segment.clear();
            }
            segment.add(block);
        }
        // 收尾：最后没被"换节"触发的这一节也要切
        if (!segment.isEmpty()) {
            chunks.addAll(splitSection(join(segment), segment.get(0)));
        }
        log.info("切块完成 段落块数={}, 切块数={}", blocks.size(), chunks.size());
        return chunks;
    }

    /**
     * 两个段落块是否属于同一节：同一页 + 同一标题。
     *
     * <p>用 Objects.equals 是因为 heading 可能是 null（文档开头没有标题）、page 也可能是 null（Word/txt）。</p>
     *
     * @param first   当前节的第一个段落块
     * @param current 待判断的段落块
     * @return true 表示可以继续并入同一节
     */
    private static boolean sameSection(ParsedBlock first, ParsedBlock current) {
        return Objects.equals(first.page(), current.page())
                && Objects.equals(first.heading(), current.heading());
    }

    /**
     * 把同一节的若干段落用换行拼成一段长文本。
     *
     * @param blocks 同一节的段落块列表（非空）
     * @return 拼接后的整节文本
     */
    private static String join(List<ParsedBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        for (ParsedBlock block : blocks) {
            if (sb.length() > 0) {
                sb.append(JOIN_SEPARATOR); // 段与段之间补换行，避免文字粘连
            }
            sb.append(block.text().strip());
        }
        return sb.toString();
    }

    /**
     * 切一节长文本：滑动窗口 + 句末回退 + 重叠。
     *
     * <p>示意（maxChars=500, overlap=50, minChars=30）：</p>
     * <pre>
     * 文本长度 1200：
     *   第 1 块 [0, 480)   —— 硬窗口是 [0,500)，但 480 处有句号，回退切到 480
     *   第 2 块 [430, 900) —— 从 480-50=430 开始，保留 50 字重叠
     *   第 3 块 [850, 1200)——最后一块切到文本结尾
     * </pre>
     *
     * @param text  这一节的完整文本
     * @param first 这一节的第一个段落块（借它的 page/heading 作为整节的元数据）
     * @return 这一节切出来的块列表
     */
    private List<ChunkDraft> splitSection(String text, ParsedBlock first) {
        List<ChunkDraft> result = new ArrayList<>();
        int length = text.length();
        int start = 0;
        while (start < length) {
            // ① 先按最大长度取一个"硬窗口"
            int end = Math.min(start + maxChars, length);
            // ② 窗口没到结尾时，尝试把切点回退到最近一个句末标点之后
            if (end < length) {
                end = findCutPoint(text, start, end);
            }
            String content = text.substring(start, end).strip();
            if (!content.isEmpty()) { // 防御：空白块不入库
                result.add(new ChunkDraft(content, first.page(), first.heading(),
                        tokenEstimator.estimate(content)));
            }
            if (end >= length) {
                break; // 已经切到结尾，结束
            }
            // ③ 下一块从本块结尾往前 overlapChars 处开始，保留上下文
            int nextStart = end - overlapChars;
            // ④ 防御：保证 start 一定比上一轮大，否则死循环（比如 overlap >= max 的异常配置）
            start = Math.max(nextStart, start + 1);
        }
        return mergeTinyTail(result);
    }

    /**
     * 找切点：在 {@code [start+minChars, hardEnd)} 里从后往前找最后一个句末标点，
     * 返回它后面的位置；找不到就硬切在 {@code hardEnd}。
     *
     * <p>为什么要从后往前找：希望在窗口内尽量"多装内容"，同时又不切断句子。</p>
     * <p>为什么有 {@code minChars} 下限：如果回退得太靠前（比如只留下 5 个字），块就太碎了，
     * 还不如硬切；所以回退最多退到 {@code start + minChars}。</p>
     *
     * @param text    整节文本
     * @param start   本块起始下标（包含）
     * @param hardEnd 本块硬窗口的结束下标（不包含）
     * @return 实际切点（不包含），取值范围 {@code [start+minChars, hardEnd]}
     */
    private int findCutPoint(String text, int start, int hardEnd) {
        int floor = start + minChars; // 回退的下限：再往前就太短了
        for (int i = hardEnd - 1; i >= floor; i--) {
            if (SENTENCE_ENDINGS.indexOf(text.charAt(i)) >= 0) {
                return i + 1; // 切在句末标点"之后"，该标点留在前一块里
            }
        }
        return hardEnd; // 区间里没有句末标点 → 只能硬切
    }

    /**
     * 尾部碎块合并：最后一块如果太短（少于 minChars），并回上一块。
     *
     * <p>为什么：检索时一条只有几个字的 chunk 几乎没有信息量，还会稀释召回；
     * 并回上一块后最多略超 maxChars（约 +minChars 字），可以接受。</p>
     * <p>只有一块时保持原样——短文档本来就只有一块，没有"上一块"可合并。</p>
     *
     * @param chunks 本节切出的块列表（可能被原地修改）
     * @return 合并后的块列表
     */
    private List<ChunkDraft> mergeTinyTail(List<ChunkDraft> chunks) {
        if (chunks.size() >= 2) {
            ChunkDraft last = chunks.get(chunks.size() - 1);
            if (last.content().length() < minChars) {
                ChunkDraft previous = chunks.get(chunks.size() - 2);
                // 用换行拼接，保留上一块的 page/heading，token 重新估算
                String merged = previous.content() + JOIN_SEPARATOR + last.content();
                chunks.set(chunks.size() - 2, new ChunkDraft(
                        merged, previous.page(), previous.heading(), tokenEstimator.estimate(merged)));
                chunks.remove(chunks.size() - 1);
            }
        }
        return chunks;
    }
}
