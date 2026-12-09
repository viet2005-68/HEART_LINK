package com.example.heartlink.swipe;

import com.example.heartlink.common.security.CurrentUser;
import com.example.heartlink.swipe.dto.SwipeRequest;
import com.example.heartlink.swipe.dto.SwipeResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/v1/swipes")
@SecurityRequirement(name = "bearerAuth")
public class SwipeController {
    private final SwipeService service;
    private final IdempotentSwipeService idempotentSwipes;

    public SwipeController(SwipeService service, IdempotentSwipeService idempotentSwipes) {
        this.service = service;
        this.idempotentSwipes = idempotentSwipes;
    }

    @PostMapping
    @Operation(summary = "Quẹt like/pass", description = "Mỗi hồ sơ chỉ quẹt một lần. Hai bên like tạo match ngay trong response.")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Đã lưu lượt quẹt hoặc trả lại phản hồi đã lưu",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = SwipeResponse.class))),
            @ApiResponse(responseCode = "400", description = "Dữ liệu không hợp lệ hoặc tự quẹt"),
            @ApiResponse(responseCode = "401", description = "Chưa xác thực"),
            @ApiResponse(responseCode = "404", description = "Hồ sơ đích không tồn tại"),
            @ApiResponse(responseCode = "409", description = "ALREADY_SWIPED hoặc IDEMPOTENCY_KEY_CONFLICT"),
            @ApiResponse(responseCode = "503", description = "SWIPE_LOCK_TIMEOUT: cặp đang bận, có thể thử lại")
    })
    public ResponseEntity<?> swipe(
            @Parameter(hidden = true) @RequestAttribute(CurrentUser.ID) Long userId,
            @Parameter(description = "Optional retry key. Use 1–128 visible ASCII characters. The response can be replayed for 24 hours.")
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody SwipeRequest request) {
        if (key == null) {
            return ResponseEntity.status(HttpStatus.CREATED).body(service.swipe(userId, request));
        }
        var reply = idempotentSwipes.swipe(userId, key, request);
        return ResponseEntity.status(reply.status()).contentType(MediaType.APPLICATION_JSON)
                .body(reply.body().getBytes(StandardCharsets.UTF_8));
    }
}
