package com.example.heartlink.recommendation;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.recommendation.dto.RecommendationResponse;
import com.example.heartlink.repository.UserRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

@Service
public class RecommendationService {
    private static final String CURSOR_VERSION = "v1";
    private static final String CURSOR_SCOPE = "rec";
    private static final int MAX_CURSOR_LENGTH = 128;

    private final UserRepository userRepository;

    public RecommendationService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Transactional(readOnly = true)
    public RecommendationResponse list(Long userId, int limit) {
        return list(userId, limit, null);
    }

    @Transactional(readOnly = true)
    public RecommendationResponse list(Long userId, int limit, String cursor) {
        if (limit < 1 || limit > 50) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LIMIT", "limit must be between 1 and 50");
        }
        Long afterId = cursor == null ? null : decodeCursor(userId, cursor);
        if (!userRepository.existsById(userId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "USER_NOT_FOUND", "User does not exist");
        }

        var page = PageRequest.of(0, limit + 1);
        var rows = afterId == null
                ? userRepository.findRecommendations(userId, page)
                : userRepository.findRecommendationsAfter(userId, afterId, page);

        boolean hasMore = rows.size() > limit;
        var profiles = rows.stream()
                .limit(limit)
                .map(p -> new RecommendationResponse.Profile(p.getId(), p.getName(), p.getBio()))
                .toList();
        String nextCursor = hasMore ? encodeCursor(userId, profiles.getLast().id()) : null;
        return new RecommendationResponse(profiles, nextCursor);
    }

    static String encodeCursor(Long userId, Long afterId) {
        String raw = CURSOR_VERSION + ":" + CURSOR_SCOPE + ":" + userId + ":" + afterId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static Long decodeCursor(Long userId, String cursor) {
        try {
            if (cursor.isEmpty() || cursor.length() > MAX_CURSOR_LENGTH || cursor.indexOf('=') >= 0) {
                throw new IllegalArgumentException();
            }
            byte[] decodedBytes = Base64.getUrlDecoder().decode(cursor);
            String decoded = new String(decodedBytes, StandardCharsets.UTF_8);
            // Ensure canonical round-trip so non-canonical trailing bits or whitespace are rejected
            if (!encodeRaw(decodedBytes).equals(cursor)) {
                throw new IllegalArgumentException();
            }
            String[] parts = decoded.split(":", -1);
            if (parts.length != 4
                    || !CURSOR_VERSION.equals(parts[0])
                    || !CURSOR_SCOPE.equals(parts[1])) {
                throw new IllegalArgumentException();
            }
            long cursorUserId = parseStrictPositiveLong(parts[2]);
            if (userId == null || cursorUserId != userId) {
                throw new IllegalArgumentException();
            }
            return parseStrictPositiveLong(parts[3]);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "Cursor is invalid for this user");
        }
    }

    private static String encodeRaw(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static long parseStrictPositiveLong(String value) {
        if (value.isEmpty() || value.charAt(0) == '+' || (value.length() > 1 && value.charAt(0) == '0')) {
            throw new IllegalArgumentException();
        }
        long parsed = Long.parseLong(value);
        if (parsed < 1) {
            throw new IllegalArgumentException();
        }
        return parsed;
    }
}
