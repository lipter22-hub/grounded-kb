package com.zhiyuan.kb.common.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.common.api.ApiResponse;
import com.zhiyuan.kb.metrics.QaMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 限流过滤器：只拦截 /api/** 请求，按客户端 IP + 接口分组计数。
 *
 * <ul>
 *   <li>/api/chat/** 使用 chat-limit（模型调用成本高，单独收紧）；</li>
 *   <li>其余 /api/** 使用 default-limit；</li>
 *   <li>超限返回 429 + 统一 JSON 结构 + Retry-After 响应头。</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final RateLimitProperties properties;
    private final RateLimiter rateLimiter;
    private final QaMetrics qaMetrics;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 兼容旧测试/手工构造的 2 参构造器（不记录限流指标）。
     */
    public RateLimitFilter(RateLimitProperties properties, RateLimiter rateLimiter) {
        this(properties, rateLimiter, null);
    }

    @Autowired
    public RateLimitFilter(RateLimitProperties properties, RateLimiter rateLimiter, QaMetrics qaMetrics) {
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.qaMetrics = qaMetrics;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !properties.isEnabled() || !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean chat = path.startsWith("/api/chat");
        String group = chat ? "chat" : "default";
        int limit = chat ? properties.getChatLimit() : properties.getDefaultLimit();
        String ip = clientIp(request);

        RateLimitDecision decision = rateLimiter.tryAcquireWithRetryAfter(
                group + ":" + ip, limit, Duration.ofSeconds(properties.getWindowSeconds()));
        if (!decision.allowed()) {
            log.warn("触发限流 ip={}, path={}, group={}, limit={}/{}s",
                    ip, path, group, limit, properties.getWindowSeconds());
            if (qaMetrics != null) {
                qaMetrics.recordRateLimitRejected(group);
            }
            writeTooManyRequests(response, decision.retryAfterSeconds());
            return;
        }
        filterChain.doFilter(request, response);
    }

    private void writeTooManyRequests(HttpServletResponse response, long retryAfterSeconds) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setCharacterEncoding("UTF-8");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        long retryAfter = retryAfterSeconds > 0 ? retryAfterSeconds : Math.max(1, properties.getWindowSeconds());
        response.setHeader("Retry-After", String.valueOf(retryAfter));
        objectMapper.writeValue(response.getWriter(),
                ApiResponse.error(HttpStatus.TOO_MANY_REQUESTS.value(), "请求过于频繁，请稍后再试"));
        response.flushBuffer();
    }

    /** 优先取代理链上的首个 X-Forwarded-For，否则用连接地址。 */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (StringUtils.hasText(forwarded)) {
            int comma = forwarded.indexOf(',');
            return (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        return request.getRemoteAddr();
    }
}
