package com.alejandro.mtostock.application.dto.reservation;

import com.alejandro.mtostock.application.dto.common.IdempotencyIgnored;
import com.alejandro.mtostock.application.dto.origin.OriginRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Request DTO used to reserve material stock for a project.
 */
public record ReservationRequest(
        @NotNull
        UUID materialId,

        @NotNull
        UUID warehouseId,

        @NotNull
        UUID projectId,

        @NotNull
        @Positive
        @Digits(integer = 13, fraction = 6)
        BigDecimal quantity,

        @IdempotencyIgnored
        Instant reservedAt,

        /**
         * Outside the idempotency fingerprint on purpose: a request left in doubt by a caller that did
         * not send it yet is repeated, after that caller is deployed, with the same key and the origin,
         * and it must get what it already created, not a 409 {@code IDEM-001}.
         */
        @Valid
        @IdempotencyIgnored
        OriginRequest origin
) {
    /** A reservation without an origin, as every one was before it existed. */
    public ReservationRequest(UUID materialId, UUID warehouseId, UUID projectId, BigDecimal quantity, Instant reservedAt) {
        this(materialId, warehouseId, projectId, quantity, reservedAt, null);
    }
}