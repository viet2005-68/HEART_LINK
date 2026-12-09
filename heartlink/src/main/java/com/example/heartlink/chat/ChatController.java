package com.example.heartlink.chat;

import com.example.heartlink.chat.dto.*;
import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.common.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@Validated
@RestController
@RequestMapping("/api/v1/matches/{matchId}/messages")
@SecurityRequirement(name = "bearerAuth")
public class ChatController {
    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Send a text message", description = "Only participants of an active match can send messages. Content: 1-2000 characters.")
    public MessageResponse send(
            @Parameter(hidden = true) @RequestAttribute(CurrentUser.ID) Long userId,
            @PathVariable @Min(1) Long matchId,
            @Valid @RequestBody SendMessageRequest request) {
        return chat.send(userId, matchId, request);
    }

    @GetMapping
    @Operation(summary = "Read older or newer messages", description = "History returns newest ID first. Use before for older messages or after for newer messages in ascending ID order. Active match participants only.")
    public MessagePageResponse list(
            @Parameter(hidden = true) @RequestAttribute(CurrentUser.ID) Long userId,
            @PathVariable @Min(1) Long matchId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) Long before,
            @Parameter(description = "Exclusive lower message ID. Use 0 to start from the beginning.",
                    schema = @Schema(type = "integer", format = "int64", minimum = "0"))
            @RequestParam(required = false) String after,
            HttpServletRequest request) {
        if (after != null && request.getParameterMap().containsKey("before")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Use only one of before and after");
        }
        return chat.list(userId, matchId, limit, before, parseAfter(after));
    }

    private Long parseAfter(String after) {
        if (after == null) {
            return null;
        }
        try {
            return Long.valueOf(after);
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Invalid after cursor");
        }
    }
}
