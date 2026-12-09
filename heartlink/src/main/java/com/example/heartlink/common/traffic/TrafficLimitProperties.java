package com.example.heartlink.common.traffic;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@ConfigurationProperties(prefix = "app.traffic.rate-limit")
public class TrafficLimitProperties {
    private boolean enabled = true;
    private int maximumEntries = 10_000;
    private Duration idleTtl = Duration.ofMinutes(15);
    private Duration cleanupInterval = Duration.ofMinutes(1);
    private int userCapacity = 60;
    private int userRefillTokens = 60;
    private Duration userRefillPeriod = Duration.ofMinutes(1);
    private int authCapacity = 5;
    private int authRefillTokens = 5;
    private Duration authRefillPeriod = Duration.ofMinutes(1);
    private List<String> trustedProxies = new ArrayList<>();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getMaximumEntries() { return maximumEntries; }
    public void setMaximumEntries(int maximumEntries) { this.maximumEntries = maximumEntries; }
    public Duration getIdleTtl() { return idleTtl; }
    public void setIdleTtl(Duration idleTtl) { this.idleTtl = idleTtl; }
    public Duration getCleanupInterval() { return cleanupInterval; }
    public void setCleanupInterval(Duration cleanupInterval) { this.cleanupInterval = cleanupInterval; }
    public int getUserCapacity() { return userCapacity; }
    public void setUserCapacity(int userCapacity) { this.userCapacity = userCapacity; }
    public int getUserRefillTokens() { return userRefillTokens; }
    public void setUserRefillTokens(int userRefillTokens) { this.userRefillTokens = userRefillTokens; }
    public Duration getUserRefillPeriod() { return userRefillPeriod; }
    public void setUserRefillPeriod(Duration userRefillPeriod) { this.userRefillPeriod = userRefillPeriod; }
    public int getAuthCapacity() { return authCapacity; }
    public void setAuthCapacity(int authCapacity) { this.authCapacity = authCapacity; }
    public int getAuthRefillTokens() { return authRefillTokens; }
    public void setAuthRefillTokens(int authRefillTokens) { this.authRefillTokens = authRefillTokens; }
    public Duration getAuthRefillPeriod() { return authRefillPeriod; }
    public void setAuthRefillPeriod(Duration authRefillPeriod) { this.authRefillPeriod = authRefillPeriod; }
    public List<String> getTrustedProxies() { return trustedProxies; }
    public void setTrustedProxies(List<String> trustedProxies) {
        this.trustedProxies = trustedProxies == null ? new ArrayList<>() : trustedProxies.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(String::trim)
                .toList();
    }
}
