package com.example.heartlink.common.traffic;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.traffic.swipe-admission")
public class SwipeAdmissionProperties {
    private boolean enabled = true;
    private int maximumInFlight = 8;
    private Duration acquireTimeout = Duration.ofMillis(250);
    private Duration retryAfter = Duration.ofSeconds(1);

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getMaximumInFlight() { return maximumInFlight; }
    public void setMaximumInFlight(int maximumInFlight) { this.maximumInFlight = maximumInFlight; }
    public Duration getAcquireTimeout() { return acquireTimeout; }
    public void setAcquireTimeout(Duration acquireTimeout) { this.acquireTimeout = acquireTimeout; }
    public Duration getRetryAfter() { return retryAfter; }
    public void setRetryAfter(Duration retryAfter) { this.retryAfter = retryAfter; }
}
