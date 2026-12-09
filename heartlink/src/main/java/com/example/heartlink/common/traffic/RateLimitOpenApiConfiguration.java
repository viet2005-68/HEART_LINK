package com.example.heartlink.common.traffic;

import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.IntegerSchema;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


@Configuration
public class RateLimitOpenApiConfiguration {

    @Bean
    OpenApiCustomizer rateLimitResponseCustomizer() {
        return openApi -> {
            if (openApi.getPaths() == null) {
                return;
            }
            openApi.getPaths().forEach((path, pathItem) -> {
                if (!path.startsWith("/api/v1/")) {
                    return;
                }
                for (Operation operation : pathItem.readOperations()) {
                    ApiResponses responses = operation.getResponses();
                    if (responses == null) {
                        responses = new ApiResponses();
                        operation.setResponses(responses);
                    }
                    if (!responses.containsKey("429")) {
                        responses.addApiResponse("429", new ApiResponse()
                                .description("Rate limit exceeded. Retry after the number of seconds in Retry-After.")
                                .addHeaderObject("Retry-After", new Header()
                                        .description("Minimum number of seconds to wait before retrying.")
                                        .schema(new IntegerSchema().minimum(java.math.BigDecimal.ONE))));
                    }
                    if ("/api/v1/swipes".equals(path)) {
                        ApiResponse unavailable = responses.get("503");
                        if (unavailable == null) {
                            unavailable = new ApiResponse();
                            responses.addApiResponse("503", unavailable);
                        }
                        unavailable.description("SWIPE_ADMISSION_REJECTED when capacity is full, or SWIPE_LOCK_TIMEOUT when the pair lock times out.");
                        unavailable.addHeaderObject("Retry-After", new Header()
                                .description("Minimum seconds before retrying. Present on SWIPE_ADMISSION_REJECTED.")
                                .schema(new IntegerSchema().minimum(java.math.BigDecimal.ONE)));
                    }
                }
            });
        };
    }
}
