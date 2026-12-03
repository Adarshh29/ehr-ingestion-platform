package io.github.adarsh.ehr.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;

/** Local-demo API keys establish tenant identity. Production identity belongs at a trusted OIDC boundary. */
public final class ApiIdentityFilter extends OncePerRequestFilter {
    public static final String CLIENT_ID = "ehr.authenticatedClientId";
    public static final String CORRELATION_ID = "ehr.correlationId";
    private final ObjectMapper mapper;
    private final List<Credential> credentials;
    private final int maxRequestBytes;

    public ApiIdentityFilter(ObjectMapper mapper, String configuredKeys, int maxRequestBytes) {
        this.mapper = mapper;
        if (maxRequestBytes < 1024 || maxRequestBytes > 1_048_576) throw new IllegalArgumentException("Invalid request limit");
        this.maxRequestBytes = maxRequestBytes;
        credentials = new ArrayList<>();
        var uniqueKeys = new HashSet<String>();
        for (String entry : configuredKeys.split(",")) {
            var pair = entry.trim().split(":", 2);
            if (pair.length != 2 || !pair[0].matches("[A-Za-z0-9._-]{1,80}") || pair[1].length() < 12
                    || !uniqueKeys.add(pair[1])) {
                throw new IllegalArgumentException("ehr.api-keys must contain unique client:key entries with keys of at least 12 characters");
            }
            credentials.add(new Credential(pair[0], pair[1].getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String suppliedCorrelation = request.getHeader("X-Correlation-ID");
        String correlation = suppliedCorrelation != null && suppliedCorrelation.matches("[A-Za-z0-9._-]{1,80}")
                ? suppliedCorrelation : UUID.randomUUID().toString();
        request.setAttribute(CORRELATION_ID, correlation);
        response.setHeader("X-Correlation-ID", correlation);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        String key = request.getHeader("X-API-Key");
        String client = null;
        if (key != null && key.length() <= 512) {
            byte[] provided = key.getBytes(StandardCharsets.UTF_8);
            for (var credential : credentials) {
                if (MessageDigest.isEqual(provided, credential.key())) client = credential.client();
            }
        }
        if (client == null) { problem(response, 401, "A valid X-API-Key is required", correlation); return; }
        request.setAttribute(CLIENT_ID, client);
        if (suppliedCorrelation != null && !suppliedCorrelation.equals(correlation)) {
            problem(response, 400, "Invalid X-Correlation-ID", correlation); return;
        }
        if (request.getContentLengthLong() > maxRequestBytes) {
            problem(response, 413, "Request exceeds the configured byte limit", correlation); return;
        }
        // Read at most limit+1 even when chunked or Content-Length is absent/untrusted.
        byte[] body = request.getInputStream().readNBytes(maxRequestBytes + 1);
        if (body.length > maxRequestBytes) {
            problem(response, 413, "Request exceeds the configured byte limit", correlation); return;
        }
        chain.doFilter(new BufferedRequest(request, body), response);
    }

    private void problem(HttpServletResponse response, int status, String detail, String correlation) throws IOException {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(status), detail);
        problem.setProperty("correlationId", correlation);
        response.setStatus(status);
        response.setContentType("application/problem+json");
        mapper.writeValue(response.getOutputStream(), problem);
    }

    private record Credential(String client, byte[] key) {}

    private static final class BufferedRequest extends HttpServletRequestWrapper {
        private final byte[] body;
        BufferedRequest(HttpServletRequest request, byte[] body) { super(request); this.body = body; }
        @Override public ServletInputStream getInputStream() {
            var bytes = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return bytes.read(); }
                @Override public int read(byte[] b, int off, int len) { return bytes.read(b, off, len); }
                @Override public boolean isFinished() { return bytes.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("Synchronous request processing only");
                }
            };
        }
        @Override public BufferedReader getReader() { return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8)); }
    }
}
