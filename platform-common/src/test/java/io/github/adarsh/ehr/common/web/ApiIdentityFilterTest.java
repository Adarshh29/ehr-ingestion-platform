package io.github.adarsh.ehr.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.assertj.core.api.Assertions.*;

class ApiIdentityFilterTest {
    private final ApiIdentityFilter filter = new ApiIdentityFilter(new ObjectMapper(), "alpha:secret-alpha-key,beta:secret-beta-key", 1024);

    @Test void identityComesFromKeyAndBodyRemainsReadable() throws Exception {
        var request = request("hello");
        request.addHeader("X-Client-ID", "beta");
        request.addHeader("X-Correlation-ID", "trace-1");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            assertThat(req.getAttribute(ApiIdentityFilter.CLIENT_ID)).isEqualTo("alpha");
            assertThat(req.getInputStream().readAllBytes()).isEqualTo("hello".getBytes(StandardCharsets.UTF_8));
        });
        assertThat(response.getHeader("X-Correlation-ID")).isEqualTo("trace-1");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test void unauthenticatedRequestNeverReachesController() throws Exception {
        var request = new MockHttpServletRequest("GET", "/v1/results/123");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Unauthorized request forwarded"));
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).contains("application/problem+json");
    }

    @Test void chunkedOversizedBodyIsRejectedDespiteUnknownLength() throws Exception {
        var request = new MockHttpServletRequest("POST", "/v1/ingestion-jobs") {
            @Override public long getContentLengthLong() { return -1; }
        };
        request.addHeader("X-API-Key", "secret-alpha-key");
        request.setContent("x".repeat(1025).getBytes(StandardCharsets.UTF_8));
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Oversize request forwarded"));
        assertThat(response.getStatus()).isEqualTo(413);
    }

    @Test void invalidCorrelationCannotReachLogs() throws Exception {
        var request = request(""); request.addHeader("X-Correlation-ID", "bad\r\nheader");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Invalid correlation forwarded"));
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getHeader("X-Correlation-ID")).doesNotContain("\r", "\n");
    }

    @Test void refusesEmptyOrAmbiguousCredentials() {
        assertThatThrownBy(() -> new ApiIdentityFilter(new ObjectMapper(), "", 1024)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ApiIdentityFilter(new ObjectMapper(), "a:same-secret-key,b:same-secret-key", 1024))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private MockHttpServletRequest request(String body) {
        var request = new MockHttpServletRequest("POST", "/v1/ingestion-jobs");
        request.addHeader("X-API-Key", "secret-alpha-key");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }
}
