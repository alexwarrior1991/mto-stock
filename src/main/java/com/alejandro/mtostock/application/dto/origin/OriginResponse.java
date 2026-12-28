package com.alejandro.mtostock.application.dto.origin;

import java.util.UUID;

/**
 * What a reservation or a movement comes from, as it was sent: its kind, the id of the order or the
 * report in its own service, and its code.
 */
public record OriginResponse(
        OriginTypeDto type,
        UUID id,
        String code
) {
}
