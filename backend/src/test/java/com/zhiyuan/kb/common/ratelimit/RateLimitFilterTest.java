package com.zhiyuan.kb.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.zhiyuan.kb.metrics.QaMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 限流过滤器单元测试：不启动 Spring 容器，直接调用过滤器验证分组、IP 维度与 429 响应。
 */
class RateLimitFilterTest {

    private RateLimitProperties properties;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        properties = new RateLimitProperties();
        properties.setEnabled(true);
        properties.setWindowSeconds(60);
        properties.setDefaultLimit(2);
        properties.setChatLimit(1);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        filter = new RateLimitFilter(properties, new SlidingWindowRateLimiter(fixedClock));
    }

    @Test
    void allowsRequestsUnderDefaultLimit() throws Exception {
        assertThat(doGet("/api/documents").getStatus()).isEqualTo(200);
        assertThat(doGet("/api/documents").getStatus()).isEqualTo(200);
    }

    @Test
    void rejectsWhenDefaultLimitExceeded() throws Exception {
        doGet("/api/documents");
        doGet("/api/documents");

        MockHttpServletResponse response = doGet("/api/documents");

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains("请求过于频繁");
    }

    @Test
    void chatGroupUsesStricterLimit() throws Exception {
        MockHttpServletRequest first = new MockHttpServletRequest("POST", "/api/chat");
        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        filter.doFilter(first, firstResponse, new MockFilterChain());
        assertThat(firstResponse.getStatus()).isNotEqualTo(429);

        MockHttpServletRequest second = new MockHttpServletRequest("POST", "/api/chat");
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        filter.doFilter(second, secondResponse, new MockFilterChain());

        assertThat(secondResponse.getStatus()).isEqualTo(429);
    }

    @Test
    void nonApiPathIsNotLimited() throws Exception {
        for (int i = 0; i < 5; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/health");
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, new MockFilterChain());
            assertThat(response.getStatus()).isEqualTo(200);
        }
    }

    @Test
    void disabledBypassesAllLimits() throws Exception {
        properties.setEnabled(false);
        for (int i = 0; i < 5; i++) {
            assertThat(doGet("/api/documents").getStatus()).isEqualTo(200);
        }
    }

    @Test
    void clientIpComesFromForwardedForHeader() throws Exception {
        MockHttpServletRequest first = new MockHttpServletRequest("GET", "/api/documents");
        first.addHeader("X-Forwarded-For", "1.1.1.1, 10.0.0.1");
        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        filter.doFilter(first, firstResponse, new MockFilterChain());
        assertThat(firstResponse.getStatus()).isEqualTo(200);

        MockHttpServletRequest second = new MockHttpServletRequest("GET", "/api/documents");
        second.addHeader("X-Forwarded-For", "1.1.1.1, 10.0.0.1");
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        filter.doFilter(second, secondResponse, new MockFilterChain());
        assertThat(secondResponse.getStatus()).isEqualTo(200);

        MockHttpServletRequest third = new MockHttpServletRequest("GET", "/api/documents");
        third.addHeader("X-Forwarded-For", "1.1.1.1");
        MockHttpServletResponse thirdResponse = new MockHttpServletResponse();
        filter.doFilter(third, thirdResponse, new MockFilterChain());
        assertThat(thirdResponse.getStatus()).isEqualTo(429);

        MockHttpServletRequest otherIp = new MockHttpServletRequest("GET", "/api/documents");
        otherIp.addHeader("X-Forwarded-For", "2.2.2.2");
        MockHttpServletResponse otherIpResponse = new MockHttpServletResponse();
        filter.doFilter(otherIp, otherIpResponse, new MockFilterChain());
        assertThat(otherIpResponse.getStatus()).isEqualTo(200);
    }

    @Test
    void keysRequestsByGroupAndClientIp() throws Exception {
        List<String> keys = new ArrayList<>();
        RateLimiter recording = (key, limit, window) -> {
            keys.add(key);
            return true;
        };
        RateLimitFilter recordingFilter = new RateLimitFilter(properties, recording);

        MockHttpServletRequest doc = new MockHttpServletRequest("GET", "/api/documents");
        doc.addHeader("X-Forwarded-For", "1.2.3.4, 10.0.0.1");
        recordingFilter.doFilter(doc, new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletRequest chat = new MockHttpServletRequest("POST", "/api/chat");
        chat.addHeader("X-Forwarded-For", "5.6.7.8");
        recordingFilter.doFilter(chat, new MockHttpServletResponse(), new MockFilterChain());

        assertThat(keys).containsExactly("default:1.2.3.4", "chat:5.6.7.8");
    }

    @Test
    void retryAfterUsesDecisionFromRateLimiter() throws Exception {
        RateLimitProperties customProps = new RateLimitProperties();
        customProps.setEnabled(true);
        customProps.setWindowSeconds(60);
        customProps.setDefaultLimit(1);
        RateLimiter rejecting = new RateLimiter() {
            @Override
            public boolean tryAcquire(String key, int limit, Duration window) {
                return false;
            }

            @Override
            public RateLimitDecision tryAcquireWithRetryAfter(String key, int limit, Duration window) {
                return RateLimitDecision.reject(17);
            }
        };
        RateLimitFilter customFilter = new RateLimitFilter(customProps, rejecting);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        customFilter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("17");
    }

    @Test
    void retryAfterFallsBackToWindowWhenDecisionHasNoValue() throws Exception {
        RateLimitProperties customProps = new RateLimitProperties();
        customProps.setEnabled(true);
        customProps.setWindowSeconds(45);
        customProps.setDefaultLimit(1);
        RateLimiter rejecting = (key, limit, window) -> false;
        RateLimitFilter customFilter = new RateLimitFilter(customProps, rejecting);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        customFilter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("45");
    }

    @Test
    void recordsRateLimitRejectedMetricWithGroup() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        RateLimitFilter metricsFilter = new RateLimitFilter(properties,
                new SlidingWindowRateLimiter(fixedClock), new QaMetrics(registry));

        // default 组：limit=2，前两次放行，第三次被拒
        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
            metricsFilter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        }
        // chat 组：limit=1，第二次被拒
        MockHttpServletRequest firstChat = new MockHttpServletRequest("POST", "/api/chat");
        metricsFilter.doFilter(firstChat, new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletRequest secondChat = new MockHttpServletRequest("POST", "/api/chat");
        MockHttpServletResponse chatResponse = new MockHttpServletResponse();
        metricsFilter.doFilter(secondChat, chatResponse, new MockFilterChain());

        assertThat(chatResponse.getStatus()).isEqualTo(429);
        assertThat(registry.get("kb.rate_limit.rejected").tag("group", "default").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("kb.rate_limit.rejected").tag("group", "chat").counter().count())
                .isEqualTo(1.0);
    }

    private MockHttpServletResponse doGet(String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
