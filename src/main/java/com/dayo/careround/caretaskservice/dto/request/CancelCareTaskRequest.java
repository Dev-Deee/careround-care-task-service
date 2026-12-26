package com.dayo.careround.caretaskservice.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CancelCareTaskRequest(
        @NotBlank @Size(max = 255) String reason
) {}
