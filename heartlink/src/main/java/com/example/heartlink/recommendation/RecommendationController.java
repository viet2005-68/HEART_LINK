package com.example.heartlink.recommendation;

import com.example.heartlink.common.security.CurrentUser;
import com.example.heartlink.recommendation.dto.RecommendationResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/recommendations")
@SecurityRequirement(name = "bearerAuth")
public class RecommendationController {
    private final RecommendationService service;

    public RecommendationController(RecommendationService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(
            summary = "Danh sách hồ sơ chưa quẹt",
            description = "Loại chính mình và hồ sơ đã like/pass, sắp xếp tăng dần theo ID. "
                    + "Bỏ trống cursor ở trang đầu; truyền next_cursor vào cursor để đọc tiếp; "
                    + "next_cursor = null nghĩa là đã tới trang cuối.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Danh sách hồ sơ và con trỏ trang kế tiếp"),
            @ApiResponse(responseCode = "400", description = "limit hoặc cursor không hợp lệ"),
            @ApiResponse(responseCode = "401", description = "Chưa xác thực")
    })
    public RecommendationResponse list(
            @Parameter(hidden = true) @RequestAttribute(CurrentUser.ID) Long userId,
            @Parameter(description = "Từ 1 đến 50, mặc định 20") @RequestParam(defaultValue = "20") int limit,
            @Parameter(description = "Con trỏ opaque từ next_cursor của trang trước; bỏ trống ở lần gọi đầu")
            @RequestParam(required = false) String cursor) {
        return service.list(userId, limit, cursor);
    }
}
