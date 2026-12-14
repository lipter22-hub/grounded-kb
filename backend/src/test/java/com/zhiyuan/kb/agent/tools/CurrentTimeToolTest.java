package com.zhiyuan.kb.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CurrentTimeTool 单元测试：Asia/Shanghai 时区换算、固定时钟格式化、无参数与工具契约。
 */
class CurrentTimeToolTest {

    @Test
    void execute_formatsCurrentTimeInAsiaShanghai() {
        // UTC 16:30:05 → 上海次日 00:30:05
        Clock clock = Clock.fixed(Instant.parse("2026-12-14T16:30:05Z"), ZoneOffset.UTC);
        CurrentTimeTool tool = new CurrentTimeTool(clock);

        assertThat(tool.execute(Map.of())).isEqualTo("2026-12-15 00:30:05");
    }

    @Test
    void execute_convertsFromSummerUtcAndOtherClockZones() {
        // UTC 04:05:06 → 上海 12:05:06
        CurrentTimeTool utc = new CurrentTimeTool(Clock.fixed(Instant.parse("2026-07-01T04:05:06Z"), ZoneOffset.UTC));
        assertThat(utc.execute(null)).isEqualTo("2026-07-01 12:05:06");

        // 时钟时区不是上海（纽约）也按 Asia/Shanghai 展示：UTC 16:00 → 上海次日 00:00
        CurrentTimeTool newYork = new CurrentTimeTool(
                Clock.fixed(Instant.parse("2026-12-31T16:00:00Z"), ZoneId.of("America/New_York")));
        assertThat(newYork.execute(Map.of())).isEqualTo("2027-01-01 00:00:00");
    }

    @Test
    void execute_defaultConstructor_returnsShanghaiFormattedNow() {
        CurrentTimeTool tool = new CurrentTimeTool();

        String result = tool.execute(Map.of());

        assertThat(result).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");
        // 与工具固定时区的当前时间格式一致（允许秒级跨越，只校验格式与年份范围）
        assertThat(result.substring(0, 4)).isBetween("2025", "2100");
    }

    @Test
    void format_usesShanghaiZone() {
        Clock clock = Clock.fixed(Instant.parse("2026-03-01T23:59:59Z"), ZoneOffset.UTC);

        assertThat(CurrentTimeTool.format(clock)).isEqualTo("2026-03-02 07:59:59");
    }

    @Test
    void nameDescriptionAndSchema_followToolContract() {
        CurrentTimeTool tool = new CurrentTimeTool();
        assertThat(tool.name()).isEqualTo("current_time");
        assertThat(tool.description()).contains("Asia/Shanghai");

        Map<String, Object> schema = tool.parametersSchema();
        assertThat(schema.get("type")).isEqualTo("object");
        assertThat(schema.get("required")).isEqualTo(java.util.List.of());
        assertThat(schema.get("properties")).isEqualTo(Map.of());
    }
}
