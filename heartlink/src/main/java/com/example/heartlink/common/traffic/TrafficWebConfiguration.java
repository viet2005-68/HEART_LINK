package com.example.heartlink.common.traffic;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
public class TrafficWebConfiguration implements WebMvcConfigurer {
    private final RateLimitInterceptor rateLimitInterceptor;
    private final SwipeAdmissionInterceptor swipeAdmissionInterceptor;

    public TrafficWebConfiguration(RateLimitInterceptor rateLimitInterceptor,
                                   SwipeAdmissionInterceptor swipeAdmissionInterceptor) {
        this.rateLimitInterceptor = rateLimitInterceptor;
        this.swipeAdmissionInterceptor = swipeAdmissionInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(rateLimitInterceptor).addPathPatterns("/api/v1/**");
        // Enforce admission after the lightweight rate-limit check and before the controller starts a transaction.
        registry.addInterceptor(swipeAdmissionInterceptor).addPathPatterns("/api/v1/swipes");
    }
}
