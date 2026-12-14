package com.zhiyuan.kb.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * TraceIdFilter 单元测试：验证请求头复用/生成、非法值替换、响应头回写与 MDC 清理（含异常路径）。
 */
class TraceIdFilterTest {

    private final TraceIdFilter filter = new TraceIdFilter();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void generates32HexTraceIdWhenHeaderMissing() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> mdcInChain.set(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)));

        String traceId = response.getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertThat(traceId).matches("[0-9a-f]{32}");
        assertThat(mdcInChain.get()).isEqualTo(traceId);
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void reusesValidIncomingTraceId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        request.addHeader(TraceIdFilter.TRACE_ID_HEADER, "Trace-123_abc.xyz");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> mdcInChain.set(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)));

        assertThat(response.getHeader(TraceIdFilter.TRACE_ID_HEADER)).isEqualTo("Trace-123_abc.xyz");
        assertThat(mdcInChain.get()).isEqualTo("Trace-123_abc.xyz");
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void acceptsExactly64CharTraceId() throws Exception {
        String traceId = "a".repeat(64);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        request.addHeader(TraceIdFilter.TRACE_ID_HEADER, traceId);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> { });

        assertThat(response.getHeader(TraceIdFilter.TRACE_ID_HEADER)).isEqualTo(traceId);
    }

    @Test
    void replacesIllegalOrTooLongTraceId() throws Exception {
        String[] invalidValues = {
                "",
                "   ",
                "a".repeat(65),
                "bad trace id",
                "trace<script>",
                "trace\r\nX-Injected: 1",
                "tracé",
        };
        for (String invalid : invalidValues) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
            request.addHeader(TraceIdFilter.TRACE_ID_HEADER, invalid);
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter.doFilter(request, response, (req, res) -> { });

            String traceId = response.getHeader(TraceIdFilter.TRACE_ID_HEADER);
            assertThat(traceId)
                    .as("非法请求头 %s 应被替换为生成的 traceId", invalid)
                    .matches("[0-9a-f]{32}")
                    .isNotEqualTo(invalid);
            assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
        }
    }

    @Test
    void cleansMdcAndKeepsResponseHeaderWhenChainThrows() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInChain = new AtomicReference<>();

        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            mdcInChain.set(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY));
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class).hasMessage("boom");

        String traceId = response.getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertThat(traceId).matches("[0-9a-f]{32}");
        assertThat(mdcInChain.get()).isEqualTo(traceId);
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void overwritesStaleMdcValueFromPreviousRequest() throws Exception {
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "stale-trace");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/documents");
        request.addHeader(TraceIdFilter.TRACE_ID_HEADER, "fresh-trace");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> mdcInChain.set(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)));

        assertThat(mdcInChain.get()).isEqualTo("fresh-trace");
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }
}
