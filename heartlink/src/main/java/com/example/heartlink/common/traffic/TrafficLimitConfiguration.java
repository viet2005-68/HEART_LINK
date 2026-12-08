package com.example.heartlink.common.traffic;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TrafficLimitProperties.class)
public class TrafficLimitConfiguration {
    @Bean
    TokenBucketRegistry tokenBucketRegistry(TrafficLimitProperties properties) {
        return new TokenBucketRegistry(properties.getMaximumEntries(), properties.getIdleTtl());
    }
}
