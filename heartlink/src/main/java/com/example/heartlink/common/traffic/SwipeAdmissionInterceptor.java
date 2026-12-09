package com.example.heartlink.common.traffic;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.time.Duration;

@Component
public class SwipeAdmissionInterceptor implements HandlerInterceptor {
    private static final String PERMIT_ATTRIBUTE = SwipeAdmissionInterceptor.class.getName() + ".permit";
    private static final String REJECTED_BODY =
            "{\"error\":{\"code\":\"SWIPE_ADMISSION_REJECTED\",\"message\":\"Swipe capacity is full; retry later\"}}";

    private final SwipeAdmissionGate gate;
    private final SwipeAdmissionProperties properties;

    public SwipeAdmissionInterceptor(SwipeAdmissionGate gate, SwipeAdmissionProperties properties) {
        this.gate = gate;
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        SwipeAdmissionGate.Permit permit = gate.acquire();
        if (permit == null) {
            writeUnavailable(response, properties.getRetryAfter());
            return false;
        }
        request.setAttribute(PERMIT_ATTRIBUTE, permit);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                Exception exception) {
        Object value = request.getAttribute(PERMIT_ATTRIBUTE);
        try {
            if (value instanceof SwipeAdmissionGate.Permit permit) {
                permit.close();
            }
        } finally {
            request.removeAttribute(PERMIT_ATTRIBUTE);
        }
    }

    private static void writeUnavailable(HttpServletResponse response, Duration retryAfter) throws IOException {
        long seconds = retryAfter.getSeconds();
        if (retryAfter.getNano() > 0 && seconds < Long.MAX_VALUE) {
            seconds++;
        }
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, seconds)));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(REJECTED_BODY);
    }
}
