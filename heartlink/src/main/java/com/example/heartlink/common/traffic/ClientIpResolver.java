package com.example.heartlink.common.traffic;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/** Resolves client IPs without trusting forwarded headers from arbitrary peers. */
public final class ClientIpResolver {
    private static final int MAX_FORWARDED_HEADER_LENGTH = 1024;
    private static final int MAX_FORWARDED_HOPS = 20;
    private final List<Network> trustedProxies;

    public ClientIpResolver(List<String> trustedProxyCidrs) {
        this.trustedProxies = trustedProxyCidrs.stream().map(Network::parse).toList();
    }

    public String resolve(String remoteAddress, String forwardedFor) {
        byte[] peer = parseAddress(remoteAddress);
        if (peer == null) {
            return "unknown";
        }
        if (!isTrusted(peer) || forwardedFor == null || forwardedFor.isBlank()
                || forwardedFor.length() > MAX_FORWARDED_HEADER_LENGTH) {
            return format(peer);
        }

        String[] parts = forwardedFor.split(",", -1);
        if (parts.length > MAX_FORWARDED_HOPS) {
            return format(peer);
        }
        List<byte[]> chain = new ArrayList<>(parts.length);
        for (String part : parts) {
            byte[] address = parseAddress(part.trim());
            if (address == null) {
                return format(peer);
            }
            chain.add(address);
        }

        for (int i = chain.size() - 1; i >= 0; i--) {
            byte[] candidate = chain.get(i);
            if (!isTrusted(candidate)) {
                return format(candidate);
            }
        }
        return format(chain.getFirst());
    }

    private boolean isTrusted(byte[] address) {
        return trustedProxies.stream().anyMatch(network -> network.contains(address));
    }

    private static byte[] parseAddress(String value) {
        if (value == null || value.isBlank() || value.indexOf('%') >= 0
                || !value.matches("[0-9a-fA-F:.]+")) {
            return null;
        }
        try {
            return normalize(InetAddress.getByName(value).getAddress());
        } catch (UnknownHostException exception) {
            return null;
        }
    }

    private static byte[] normalize(byte[] address) {
        if (address.length == 16) {
            boolean mappedIpv4 = true;
            for (int i = 0; i < 10; i++) {
                mappedIpv4 &= address[i] == 0;
            }
            mappedIpv4 &= address[10] == (byte) 0xff && address[11] == (byte) 0xff;
            if (mappedIpv4) {
                return java.util.Arrays.copyOfRange(address, 12, 16);
            }
        }
        return address;
    }

    private static String format(byte[] address) {
        try {
            return InetAddress.getByAddress(address).getHostAddress();
        } catch (UnknownHostException exception) {
            throw new IllegalArgumentException("Invalid IP address bytes", exception);
        }
    }

    private record Network(byte[] address, int prefixLength) {
        private static Network parse(String cidr) {
            String[] parts = cidr.trim().split("/", -1);
            if (parts.length > 2) {
                throw new IllegalArgumentException("Invalid trusted proxy CIDR");
            }
            byte[] address = parseAddress(parts[0]);
            if (address == null) {
                throw new IllegalArgumentException("Trusted proxy must be a numeric IP or CIDR");
            }
            int maxPrefix = address.length * 8;
            int prefix = parts.length == 1 ? maxPrefix : Integer.parseInt(parts[1]);
            if (prefix < 0 || prefix > maxPrefix) {
                throw new IllegalArgumentException("Trusted proxy CIDR prefix is out of range");
            }
            return new Network(address, prefix);
        }

        private boolean contains(byte[] candidate) {
            if (address.length != candidate.length) {
                return false;
            }
            int wholeBytes = prefixLength / 8;
            int remainingBits = prefixLength % 8;
            for (int i = 0; i < wholeBytes; i++) {
                if (address[i] != candidate[i]) {
                    return false;
                }
            }
            if (remainingBits == 0) {
                return true;
            }
            int mask = 0xff << (8 - remainingBits);
            return (address[wholeBytes] & mask) == (candidate[wholeBytes] & mask);
        }
    }
}
