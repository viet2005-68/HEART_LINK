package com.example.heartlink.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("app.notifications.stream")
public record NotificationStreamProperties(
        @DefaultValue("256") int maximumConnections,
        @DefaultValue("3") int maximumPerUser,
        @DefaultValue("4") int writerThreads,
        @DefaultValue("16") int pendingPerConnection) {
    public NotificationStreamProperties {
        if (maximumConnections < 1 || maximumPerUser < 1 || writerThreads < 1 || pendingPerConnection < 1) {
            throw new IllegalArgumentException("Notification stream capacity settings must be positive");
        }
    }
}
