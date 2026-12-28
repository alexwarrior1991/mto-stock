package com.alejandro.mtostock.application.dto.origin;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * What a reservation or an output comes from: the maintenance order or the production report that
 * asked for it. Optional as a whole; when it is sent, the three go together.
 */
public record OriginRequest(
        @NotNull
        OriginTypeDto type,

        @NotNull
        UUID id,

        @NotBlank
        @Size(max = 64)
        String code
) {
    /**
     * The code is stored trimmed: the {@code originCode} filter compares it exactly.
     */
    public OriginRequest {
        code = code == null ? null : code.trim();
    }
}
