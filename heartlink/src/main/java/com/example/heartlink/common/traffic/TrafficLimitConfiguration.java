package com.example.heartlink.common.traffic;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({TrafficLimitProperties.class, SwipeAdmissionProperties.class})
public class TrafficLimitConfiguration {
    @Bean
    TokenBucketRegistry tokenBucketRegistry(TrafficLimitProperties properties) {
        return new TokenBucketRegistry(properties.getMaximumEntries(), properties.getIdleTtl());
    }

    @Bean
    ClientIpResolver clientIpResolver(TrafficLimitProperties properties) {
        return new ClientIpResolver(properties.getTrustedProxies());
    }

    @Bean
    TokenBucketRegistry.Policy userRateLimitPolicy(TrafficLimitProperties properties) {
        return new TokenBucketRegistry.Policy(properties.getUserCapacity(), properties.getUserRefillTokens(),
                properties.getUserRefillPeriod());
    }

    @Bean
    TokenBucketRegistry.Policy authRateLimitPolicy(TrafficLimitProperties properties) {
        return new TokenBucketRegistry.Policy(properties.getAuthCapacity(), properties.getAuthRefillTokens(),
                properties.getAuthRefillPeriod());
    }
}
