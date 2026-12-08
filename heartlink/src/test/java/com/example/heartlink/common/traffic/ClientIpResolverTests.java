package com.example.heartlink.common.traffic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClientIpResolverTests {
    @Test
    void ignoresForwardedHeaderWhenPeerIsNotTrusted() {
        var resolver = new ClientIpResolver(List.of());

        assertThat(resolver.resolve("198.51.100.5", "203.0.113.8")).isEqualTo("198.51.100.5");
    }

    @Test
    void walksForwardedChainFromTrustedProxyToFirstUntrustedAddress() {
        var resolver = new ClientIpResolver(List.of("10.0.0.0/8"));

        assertThat(resolver.resolve("10.0.0.2", "203.0.113.7, 10.0.0.1"))
                .isEqualTo("203.0.113.7");
    }

    @Test
    void fallsBackToPeerAddressWhenForwardedChainIsMalformed() {
        var resolver = new ClientIpResolver(List.of("10.0.0.0/8"));

        assertThat(resolver.resolve("10.0.0.2", "spoofed.example"))
                .isEqualTo("10.0.0.2");
    }

    @Test
    void rejectsInvalidTrustedProxyNetworksAtStartup() {
        assertThatThrownBy(() -> new ClientIpResolver(List.of("not-an-ip")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
