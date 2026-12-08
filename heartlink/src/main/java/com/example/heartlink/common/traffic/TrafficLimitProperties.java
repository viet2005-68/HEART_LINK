package com.example.heartlink.common.traffic;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.traffic.rate-limit")
public class TrafficLimitProperties {
    private boolean enabled = true;
    private int maximumEntries = 10_000;
    private Duration idleTtl = Duration.ofMinutes(15);
    private Duration cleanupInterval = Duration.ofMinutes(1);

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getMaximumEntries() { return maximumEntries; }
    public void setMaximumEntries(int maximumEntries) { this.maximumEntries = maximumEntries; }
    public Duration getIdleTtl() { return idleTtl; }
    public void setIdleTtl(Duration idleTtl) { this.idleTtl = idleTtl; }
    public Duration getCleanupInterval() { return cleanupInterval; }
    public void setCleanupInterval(Duration cleanupInterval) { this.cleanupInterval = cleanupInterval; }
}
