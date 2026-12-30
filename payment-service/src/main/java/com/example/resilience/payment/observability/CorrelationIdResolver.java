package com.example.resilience.payment.observability;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.regex.Pattern;

@Component
public class CorrelationIdResolver {

    static final String REQUEST_ATTRIBUTE = CorrelationIdResolver.class.getName() + ".correlationId";
    static final String HEADER_NAME = "X-Correlation-ID";
    private static final Pattern VALID_CORRELATION_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    public String resolve(HttpServletRequest request) {
        Object existing = request.getAttribute(REQUEST_ATTRIBUTE);
        if (existing instanceof String correlationId) {
            return correlationId;
        }
        return resolve(request.getHeader(HEADER_NAME));
    }

    public String resolve(String candidate) {
        if (candidate != null && VALID_CORRELATION_ID.matcher(candidate).matches()) {
            return candidate;
        }
        return UUID.randomUUID().toString();
    }
}
