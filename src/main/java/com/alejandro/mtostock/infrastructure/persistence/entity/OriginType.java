package com.alejandro.mtostock.infrastructure.persistence.entity;

/**
 * Lo que pidio una reserva o un movimiento desde otro servicio. Los valores son los del tipo
 * {@code origin_type} de PostgreSQL ({@code V15}): uno nuevo va a los dos sitios.
 */
public enum OriginType {
    /** Una orden de {@code mto-maintenance} ({@code MO-000001}). */
    MAINTENANCE_ORDER,
    /** Un parte diario de {@code mto-production} ({@code PR-000001}). */
    PRODUCTION_REPORT
}
