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
 * 切块器：把解析出来的"段落块"加工成"检索块"。
 *
 * <p>为什么不能直接用 ParsedBlock 去检索？因为段落长短太不均匀：PDF 一页可能 2000 字，
 * 超过模型上下文；Word 一段可能只有 20 字，单独检索信息太少。所以统一切成
 * "约 maxChars 字、相邻块重叠 overlapChars 字、优先在句末标点处断开"的检索单元。</p>
 *
 * <p>流程分两步：</p>
 * <ol>
 *   <li><b>合并</b>：heading 和 page 相同的连续段落先拼成一段长文本（结构相同才合并，
 *       这样块的页码/标题元数据是准确的）；</li>
 *   <li><b>切分</b>：对每段长文本做滑动窗口切分，窗口末尾优先回退到最近的句号/问号/分号/换行处，
 *       保证不把一句话切成两半；下一块从前一块结尾往前 overlapChars 字处开始，保留上下文。</li>
 * </ol>
 *
 * <p>三个参数都来自 application.yml 的 app.chunk 节点，压测/调参时不用改代码。</p>
 *
 * @author zhiyuan
 */
@Component
public class ChunkSplitter {

    private static final Logger log = LoggerFactory.getLogger(ChunkSplitter.class);

    /** 合并段落时用的分隔符。 */
    private static final String JOIN_SEPARATOR = "\n";

    /** 可以被当作"句子结束"的字符：中文句末 + 英文句末 + 换行。 */
    private static final String SENTENCE_ENDINGS = "。！？!?；;.\n";

    private final int maxChars;
    private final int overlapChars;
    private final int minChars;
    private final TokenEstimator tokenEstimator;

    public ChunkSplitter(@Value("${app.chunk.max-chars:500}") int maxChars,
                         @Value("${app.chunk.overlap-chars:50}") int overlapChars,
                         @Value("${app.chunk.min-chars:30}") int minChars,
                         TokenEstimator tokenEstimator) {
        // 启动时就校验参数，配置写错立刻报错，而不是生产环境切出怪块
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
     * 把解析结果切成检索块。
     *
     * @param blocks 解析器输出的段落块，可为 null/空
     * @return 切好的块；没有有效内容时返回空列表
     */
    public List<ChunkDraft> split(List<ParsedBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }
        List<ChunkDraft> chunks = new ArrayList<>();
        List<ParsedBlock> segment = new ArrayList<>();
        for (ParsedBlock block : blocks) {
            if (block == null || block.text() == null || block.text().isBlank()) {
                continue; // 防御：解析器理论上已过滤空块，这里再兜一层
            }
            // heading/page 变了就说明换了一节，先把上一节切完
            if (!segment.isEmpty() && !sameSection(segment.get(0), block)) {
                chunks.addAll(splitSection(join(segment), segment.get(0)));
                segment.clear();
            }
            segment.add(block);
        }
        if (!segment.isEmpty()) {
            chunks.addAll(splitSection(join(segment), segment.get(0)));
        }
        log.info("切块完成 段落块数={}, 切块数={}", blocks.size(), chunks.size());
        return chunks;
    }

    /** 两个段落块是否属于同一节（同一页 + 同一标题）。 */
    private static boolean sameSection(ParsedBlock first, ParsedBlock current) {
        return Objects.equals(first.page(), current.page())
                && Objects.equals(first.heading(), current.heading());
    }

    /** 把同一节的若干段落用换行拼成一段长文本。 */
    private static String join(List<ParsedBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        for (ParsedBlock block : blocks) {
            if (sb.length() > 0) {
                sb.append(JOIN_SEPARATOR);
            }
            sb.append(block.text().strip());
        }
        return sb.toString();
    }

    /**
     * 切一节长文本：滑动窗口 + 句末回退 + 重叠。
     *
     * @param text  这一节的完整文本
     * @param first 这一节的第一个块（借它的 page/heading 作为元数据）
     */
    private List<ChunkDraft> splitSection(String text, ParsedBlock first) {
        List<ChunkDraft> result = new ArrayList<>();
        int length = text.length();
        int start = 0;
        while (start < length) {
            // 先按最大长度取一个硬窗口
            int end = Math.min(start + maxChars, length);
            // 窗口没到结尾时，尝试把切点回退到最近一个句末标点之后
            if (end < length) {
                end = findCutPoint(text, start, end);
            }
            String content = text.substring(start, end).strip();
            if (!content.isEmpty()) {
                result.add(new ChunkDraft(content, first.page(), first.heading(),
                        tokenEstimator.estimate(content)));
            }
            if (end >= length) {
                break; // 已经切到结尾
            }
            // 下一块从本块结尾往前 overlapChars 处开始，保留一点上下文
            int nextStart = end - overlapChars;
            // 防御：保证 start 一定前进，否则死循环
            start = Math.max(nextStart, start + 1);
        }
        return mergeTinyTail(result);
    }

    /**
     * 找切点：在 [start+minChars, hardEnd) 里从后往前找最后一个句末标点，返回它后面的位置；
     * 找不到就硬切在 hardEnd。minChars 防止切出过短的碎块。
     */
    private int findCutPoint(String text, int start, int hardEnd) {
        int floor = start + minChars;
        for (int i = hardEnd - 1; i >= floor; i--) {
            if (SENTENCE_ENDINGS.indexOf(text.charAt(i)) >= 0) {
                return i + 1;
            }
        }
        return hardEnd;
    }

    /**
     * 最后一块如果太短（少于 minChars），并回上一块，避免检索时出现没信息量的碎块。
     * 只有一块时保持原样（短文档本来就只有一个块）。
     */
    private List<ChunkDraft> mergeTinyTail(List<ChunkDraft> chunks) {
        if (chunks.size() >= 2) {
            ChunkDraft last = chunks.get(chunks.size() - 1);
            if (last.content().length() < minChars) {
                ChunkDraft previous = chunks.get(chunks.size() - 2);
                String merged = previous.content() + JOIN_SEPARATOR + last.content();
                chunks.set(chunks.size() - 2, new ChunkDraft(
                        merged, previous.page(), previous.heading(), tokenEstimator.estimate(merged)));
                chunks.remove(chunks.size() - 1);
            }
        }
        return chunks;
    }
}
