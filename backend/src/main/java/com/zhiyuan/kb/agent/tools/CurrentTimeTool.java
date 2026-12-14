package com.zhiyuan.kb.agent.tools;

import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 当前时间工具：返回 Asia/Shanghai 时区的当前时间（yyyy-MM-dd HH:mm:ss）。
 *
 * <p>无参数；提供包级构造器注入 {@link Clock} 便于单元测试固定时间。</p>
 */
@Component
public class CurrentTimeTool implements AgentTool {

    /** 固定展示时区：Asia/Shanghai（与项目其他时间展示口径一致）。 */
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 输出格式：yyyy-MM-dd HH:mm:ss。 */
    static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Clock clock;

    @Autowired
    public CurrentTimeTool() {
        this(Clock.system(ZONE));
    }

    /** 测试用构造器：注入固定时钟。 */
    CurrentTimeTool(Clock clock) {
        this.clock = clock;
    }

    @Override
    public String name() {
        return "current_time";
    }

    @Override
    public String description() {
        return "获取当前日期与时间（Asia/Shanghai 时区，格式 yyyy-MM-dd HH:mm:ss）。";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of());
        schema.put("required", List.of());
        return schema;
    }

    @Override
    public String execute(Map<String, Object> args) {
        return format(clock);
    }

    /** 按 Asia/Shanghai 时区格式化给定时间的当前时刻。 */
    static String format(Clock clock) {
        return ZonedDateTime.now(clock.withZone(ZONE)).format(FORMATTER);
    }
}
