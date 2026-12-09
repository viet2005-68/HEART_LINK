package com.example.heartlink.match;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.entity.Match;
import com.example.heartlink.entity.MatchStatus;
import com.example.heartlink.entity.User;
import com.example.heartlink.match.dto.MatchPageResponse;
import com.example.heartlink.match.dto.MatchResponse;
import com.example.heartlink.match.dto.MatchUserResponse;
import com.example.heartlink.notification.NotificationService;
import com.example.heartlink.repository.MatchRepository;
import com.example.heartlink.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class MatchService {
    private final MatchRepository matchRepository;
    private final UserRepository userRepository;
    private final NotificationService notificationService;

    public MatchService(MatchRepository matchRepository, UserRepository userRepository,
                        NotificationService notificationService) {
        this.matchRepository = matchRepository;
        this.userRepository = userRepository;
        this.notificationService = notificationService;
    }

    /**
     * Internal write operation for the swipe workflow, after it establishes mutual likes.
     * The caller owns reciprocal-like validation/concurrency control; this operation stores
     * the canonical pair and both notifications atomically. There is no public create-match API.
     */
    @Transactional
    public Match createForMutualLike(User first, User second) {
        if (first.getId().equals(second.getId())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SELF_MATCH", "A user cannot match with themselves");
        }
        boolean ordered = first.getId() < second.getId();
        var match = matchRepository.saveAndFlush(Match.builder()
                .userA(ordered ? first : second)
                .userB(ordered ? second : first)
                .status(MatchStatus.ACTIVE)
                .build());
        notificationService.recordMatchCreated(match);
        return match;
    }

    @Transactional(readOnly = true)
    public MatchPageResponse listActive(Long userId, int limit, long offset) {
        requireUser(userId);
        if (offset > Integer.MAX_VALUE) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_OFFSET", "offset is too large");
        }
        long total = matchRepository.countActiveByUserId(userId);
        if (total == 0 || offset >= total) {
            return new MatchPageResponse(List.of(), limit, offset, total);
        }
        var items = matchRepository.findActivePageByUserId(userId, limit, offset)
                .stream()
                .map(row -> new MatchResponse(
                        row.getId(),
                        new MatchUserResponse(row.getPartnerId(), row.getPartnerName(), row.getPartnerBio()),
                        row.getStatus(),
                        row.getCreatedAt()))
                .toList();
        return new MatchPageResponse(items, limit, offset, total);
    }

    @Transactional
    public void cancel(Long userId, Long matchId) {
        requireUser(userId);
        int updated = matchRepository.cancelForUser(
                matchId, userId, MatchStatus.ACTIVE, MatchStatus.CANCELLED);
        if (updated == 0) {
            if (matchRepository.existsByIdAndStatus(matchId, MatchStatus.ACTIVE)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "MATCH_FORBIDDEN",
                        "Only participants can cancel this match");
            }
            throw new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND",
                    "Active match was not found");
        }
    }

    private void requireUser(Long userId) {
        if (!userRepository.existsById(userId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "USER_NOT_FOUND", "User does not exist");
        }
    }
}
