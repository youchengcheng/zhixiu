package com.ycc.zhixiucloud.request;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public final class ConciergeRequest {

    private ConciergeRequest() {
    }

    public record CreateSession(@Size(max = 80) String title) {
    }

    public record Chat(@NotNull UUID requestId, @NotBlank @Size(max = 1000) String content, @Positive Long orderId) {
    }

    public enum Scope { FIRST_PAGE, ALL }

    public record SelectOperation(@Positive Long targetId, Scope scope) {
        @AssertTrue(message = "请选择一个办理目标或一个审核范围")
        public boolean isSingleSelection() {
            return (targetId == null) != (scope == null);
        }
    }

    public record ConfirmOperation(@Min(1) @Max(5) Integer score, @Size(max = 500) String content,
                                   @Size(max = 64) String reviewToken, JsonNode details) {
    }
}
