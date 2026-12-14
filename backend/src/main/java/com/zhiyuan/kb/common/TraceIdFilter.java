package com.zhiyuan.kb.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 链路追踪过滤器：为每个 HTTP 请求确定一个 traceId，写入日志 MDC 与响应头 {@code X-Trace-Id}。
 *
 * <ul>
 *   <li>请求头 {@code X-Trace-Id} 合法（非空、长度 1~64、仅字母/数字/下划线/点/连字符）时复用；</li>
 *   <li>否则生成 32 位十六进制 UUID（去掉连字符）；</li>
 *   <li>响应头回写最终的 traceId，便于前端/排障时按 traceId 关联服务端日志；</li>
 *   <li>无论链路后续是否抛异常，finally 中都会清理 MDC，避免线程复用导致 traceId 串号。</li>
 * </ul>
 *
 * <p>顺序为 {@link Ordered#HIGHEST_PRECEDENCE}，早于限流过滤器（+10），因此被限流返回 429 的
 * 响应同样带有 {@code X-Trace-Id}。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    /** 请求/响应头名称。 */
    public static final String TRACE_ID_HEADER = "X-Trace-Id";

    /** MDC 中的键名，与 logging.pattern.level 中的 %X{traceId} 对应。 */
    public static final String TRACE_ID_MDC_KEY = "traceId";

    /** 合法 traceId：1~64 位，仅允许字母、数字、下划线、点、连字符；防止日志注入/响应头注入。 */
    private static final Pattern VALID_TRACE_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String traceId = resolveTraceId(request);
        MDC.put(TRACE_ID_MDC_KEY, traceId);
        response.setHeader(TRACE_ID_HEADER, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(TRACE_ID_MDC_KEY);
        }
    }

    /**
     * 解析/生成 traceId：合法请求头复用，否则生成 32 位 hex。
     */
    static String resolveTraceId(HttpServletRequest request) {
        String incoming = request.getHeader(TRACE_ID_HEADER);
        if (incoming != null && VALID_TRACE_ID.matcher(incoming).matches()) {
            return incoming;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }
}
