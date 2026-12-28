package com.alejandro.mtostock.infrastructure.persistence.specification;

import com.alejandro.mtostock.infrastructure.persistence.entity.StockMovement;
import com.alejandro.mtostock.infrastructure.persistence.entity.StockMovementType;
import org.springframework.data.jpa.domain.Specification;

import java.time.Instant;
import java.util.UUID;

/**
 * Composable Specifications for append-only stock ledger searches.
 */
public final class StockMovementSpecification {

    private StockMovementSpecification() {
    }

    public static Specification<StockMovement> typeEquals(StockMovementType type) {
        return SpecificationUtils.equalsEnum("type", type);
    }

    public static Specification<StockMovement> warehouseIdEquals(UUID warehouseId) {
        return SpecificationUtils.associationIdEquals("warehouse", warehouseId);
    }

    public static Specification<StockMovement> projectIdEquals(UUID projectId) {
        return SpecificationUtils.associationIdEquals("project", projectId);
    }

    public static Specification<StockMovement> materialIdEquals(UUID materialId) {
        return SpecificationUtils.associationIdEquals("material", materialId);
    }

    public static Specification<StockMovement> occurredAtFrom(Instant fromInclusive) {
        if (fromInclusive == null) {
            return SpecificationUtils.alwaysTrue();
        }
        return (root, query, criteriaBuilder) -> criteriaBuilder.greaterThanOrEqualTo(root.get("occurredAt"), fromInclusive);
    }

    public static Specification<StockMovement> occurredAtTo(Instant toInclusive) {
        if (toInclusive == null) {
            return SpecificationUtils.alwaysTrue();
        }
        return (root, query, criteriaBuilder) -> criteriaBuilder.lessThanOrEqualTo(root.get("occurredAt"), toInclusive);
    }

    /**
     * Los apuntes que registro ese usuario: su nombre de usuario exacto, tal como esta guardado en
     * {@code created_by} (el {@code preferred_username} del token, {@code system} o {@code unknown}),
     * recortado y distinguiendo mayusculas. Lo sirve {@code idx_stock_movement_created_by_occurred_at}
     * ({@code V14}); con un trozo del nombre, o con {@code lower(...)}, no lo serviria ningun indice y
     * cada pagina leeria el libro entero.
     */
    public static Specification<StockMovement> createdByEquals(String user) {
        return SpecificationUtils.equalsText("createdBy", user);
    }

    /**
     * Los apuntes de una orden o de un parte: su codigo exacto ({@code MO-000001}), recortado y
     * distinguiendo mayusculas, como el usuario. Lo sirve {@code idx_stock_movement_origin_code_occurred_at}
     * ({@code V15}).
     */
    public static Specification<StockMovement> originCodeEquals(String originCode) {
        return SpecificationUtils.embeddedTextEquals("origin", "code", originCode);
    }
}