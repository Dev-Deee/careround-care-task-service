package com.dayo.careround.caretaskservice.dto.request;

import com.dayo.careround.caretaskservice.data.models.enums.RefusalKind;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RefuseCareTaskRequest(
        @NotBlank @Size(max = 255) String reason,
        RefusalKind kind // left out means UNSAFE, the only meaning a refusal had before
) {}
