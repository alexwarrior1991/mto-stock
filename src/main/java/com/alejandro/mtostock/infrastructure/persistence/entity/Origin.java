package com.alejandro.mtostock.infrastructure.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.UUID;

/**
 * De donde viene una reserva o un movimiento: la orden de mantenimiento o el parte de produccion que
 * lo pidio, con su id (para enlazar a su ficha) y su codigo (para leerlo y filtrar por el).
 *
 * <p>Van los tres o ninguno: lo exige la peticion (400) y un {@code CHECK} de cada tabla ({@code V15}).
 * Sin origen las tres columnas son nulas y Hibernate (y Envers, en el historial) dejan el campo a
 * {@code null}. El id es de otro servicio: sin clave ajena.
 */
@Embeddable
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PUBLIC)
@AllArgsConstructor
@EqualsAndHashCode
@ToString
public class Origin {

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "origin_type", columnDefinition = "origin_type")
    private OriginType type;

    @Column(name = "origin_id")
    private UUID id;

    @Column(name = "origin_code", length = 64)
    private String code;

    /** Otra instancia con lo mismo: un embebido no se comparte entre dos filas. */
    public Origin copy() {
        return new Origin(type, id, code);
    }
}
