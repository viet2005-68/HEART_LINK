package com.example.heartlink.notification;

import com.example.heartlink.common.error.ApiError;
import com.example.heartlink.common.security.CurrentUser;
import com.example.heartlink.notification.dto.NotificationPageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;

@RestController
@RequestMapping("/api/v1/notifications")
@SecurityRequirement(name = "bearerAuth")
public class NotificationController {
    private final NotificationService notifications;
    private final NotificationStream stream;

    public NotificationController(NotificationService notifications, NotificationStream stream) {
        this.notifications = notifications;
        this.stream = stream;
    }

    @GetMapping
    @Operation(summary = "Notification history", description = "Own notifications, newest ID first. "
            + "Use next_cursor for older pages; omit cursor to refresh the latest page after reconnecting.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Notification page"),
            @ApiResponse(responseCode = "400", description = "Invalid limit or cursor", content = @Content),
            @ApiResponse(responseCode = "401", description = "Missing/invalid token or user", content = @Content)
    })
    public NotificationPageResponse list(
            @Parameter(hidden = true) @RequestAttribute(CurrentUser.ID) Long userId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) String cursor) {
        return notifications.list(userId, limit, cursor);
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Live notification and chat hint stream", description = "Authenticated SSE. "
            + "match.created has a notification ID and data {notification_id, match_id}. "
            + "message.created has data {match_id, message_id} and omits the SSE id field. "
            + "Ends when the JWT expires. Reconnect and recover changes through REST. Multiple devices are supported.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "SSE connection"),
            @ApiResponse(responseCode = "401", description = "Missing/invalid token or user", content = @Content),
            @ApiResponse(responseCode = "429", description = "SSE_USER_LIMIT or RATE_LIMITED",
                    headers = @Header(name = "Retry-After", description = "Present on RATE_LIMITED responses",
                            schema = @Schema(type = "integer", minimum = "1")),
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = ApiError.class))),
            @ApiResponse(responseCode = "503", description = "SSE_CAPACITY_EXHAUSTED",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = ApiError.class)))
    })
    public ResponseEntity<SseEmitter> subscribe(
            @Parameter(hidden = true) @RequestAttribute(CurrentUser.ID) Long userId,
            @Parameter(hidden = true) @RequestAttribute(CurrentUser.EXPIRES_AT) Instant expiresAt,
            HttpServletRequest request) {
        notifications.requireUser(userId);
        var connection = stream.subscribe(userId, expiresAt);
        request.setAttribute(NotificationStreamConfiguration.SUBSCRIPTION_ATTRIBUTE, connection);
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header("Cache-Control", "no-cache, no-transform")
                .header("X-Accel-Buffering", "no")
                .body(connection.emitter());
    }
}
