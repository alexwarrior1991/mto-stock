package com.alejandro.mtostock.application.dto.stock;

import com.alejandro.mtostock.application.dto.common.BlankText;
import com.alejandro.mtostock.application.dto.common.IdempotencyIgnored;
import com.alejandro.mtostock.application.dto.origin.OriginRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Request DTO used to register stock leaving a warehouse.
 */
public record StockMovementOutputRequest(
        @NotNull
        UUID materialId,

        @NotNull
        UUID warehouseId,

        UUID projectId,

        UUID reservationId,

        @NotNull
        @Positive
        @Digits(integer = 13, fraction = 6)
        BigDecimal quantity,

        @IdempotencyIgnored
        Instant occurredAt,

        @Size(max = 128)
        String externalReference,

        String notes,

        /**
         * Outside the idempotency fingerprint on purpose, like in {@code ReservationRequest}: the same
         * key repeated with the origin answers what the first request created. An output that consumes a
         * reservation takes the reservation's origin, and this one only when the reservation has none.
         */
        @Valid
        @IdempotencyIgnored
        OriginRequest origin
) {
    /**
     * A blank external reference means "no reference": it becomes {@code null} here, at the API
     * boundary, instead of reaching the column's not-blank check as a server error.
     */
    public StockMovementOutputRequest {
        externalReference = BlankText.toNull(externalReference);
    }

    /** An output without an origin, as every one was before it existed. */
    public StockMovementOutputRequest(UUID materialId, UUID warehouseId, UUID projectId, UUID reservationId, BigDecimal quantity,
                                      Instant occurredAt, String externalReference, String notes) {
        this(materialId, warehouseId, projectId, reservationId, quantity, occurredAt, externalReference, notes, null);
    }
}