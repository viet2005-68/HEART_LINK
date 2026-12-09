package com.example.heartlink.chat.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record MessagePageResponse(List<MessageResponse> items,
                                  @JsonProperty("next_before") Long nextBefore,
                                  @JsonProperty("next_after") @JsonInclude(JsonInclude.Include.NON_NULL) Long nextAfter,
                                  @JsonProperty("has_more") @JsonInclude(JsonInclude.Include.NON_NULL) Boolean hasMore) {}
