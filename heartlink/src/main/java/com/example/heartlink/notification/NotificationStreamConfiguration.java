package com.example.heartlink.notification;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(NotificationStreamProperties.class)
class NotificationStreamConfiguration implements WebMvcConfigurer {
    static final String SUBSCRIPTION_ATTRIBUTE = NotificationStreamConfiguration.class.getName() + ".connection";

    private final NotificationStream stream;

    NotificationStreamConfiguration(NotificationStream stream) {
        this.stream = stream;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new AsyncHandlerInterceptor() {
            @Override
            public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                                                       Object handler) {
                if (request.getAttribute(SUBSCRIPTION_ATTRIBUTE) instanceof NotificationStream.Connection connection) {
                    request.removeAttribute(SUBSCRIPTION_ATTRIBUTE);
                    stream.start(connection);
                }
            }
        }).addPathPatterns("/api/v1/notifications/stream");
    }
}
