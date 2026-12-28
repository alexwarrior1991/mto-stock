package com.alejandro.mtostock.infrastructure.persistence.specification;

import com.alejandro.mtostock.infrastructure.persistence.entity.Reservation;
import com.alejandro.mtostock.infrastructure.persistence.entity.ReservationStatus;
import org.springframework.data.jpa.domain.Specification;

import java.util.UUID;

/**
 * Composable Specifications for reservation searches by related aggregate and status.
 */
public final class ReservationSpecification {

    private ReservationSpecification() {
    }

    public static Specification<Reservation> warehouseIdEquals(UUID warehouseId) {
        return SpecificationUtils.associationIdEquals("warehouse", warehouseId);
    }

    public static Specification<Reservation> statusEquals(ReservationStatus status) {
        return SpecificationUtils.equalsEnum("status", status);
    }

    public static Specification<Reservation> projectIdEquals(UUID projectId) {
        return SpecificationUtils.associationIdEquals("project", projectId);
    }

    public static Specification<Reservation> materialIdEquals(UUID materialId) {
        return SpecificationUtils.associationIdEquals("material", materialId);
    }

    /**
     * Las reservas de una orden o de un parte: su codigo exacto ({@code MO-000001}), recortado y
     * distinguiendo mayusculas. Lo sirve {@code idx_reservation_origin_code_reserved_at} ({@code V15}).
     */
    public static Specification<Reservation> originCodeEquals(String originCode) {
        return SpecificationUtils.embeddedTextEquals("origin", "code", originCode);
    }
}