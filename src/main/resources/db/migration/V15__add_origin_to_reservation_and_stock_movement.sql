-- El origen de una reserva y de un movimiento: la orden de mantenimiento (MO-000001) o el parte de
-- produccion (PR-000001) que lo pidio, con su id en su servicio (para enlazar a su ficha) y su codigo
-- (para leerlo y filtrar por el). Opcional: lo anterior se queda sin el, y nada se rellena aqui (los
-- movimientos de antes siguen ensenando su external_reference).
--
-- Un tipo enum, como los demas estados y tipos del esquema. Un origen nuevo es un
-- ALTER TYPE origin_type ADD VALUE y su constante en OriginType.
CREATE TYPE origin_type AS ENUM (
    'MAINTENANCE_ORDER',
    'PRODUCTION_REPORT'
);

-- origin_id es de otro servicio: sin clave ajena.
ALTER TABLE reservation
    ADD COLUMN origin_type origin_type,
    ADD COLUMN origin_id uuid,
    ADD COLUMN origin_code varchar(64),
    -- O van los tres o ninguno, y el codigo no va en blanco.
    ADD CONSTRAINT ck_reservation_origin_complete CHECK (
        (origin_type IS NULL AND origin_id IS NULL AND origin_code IS NULL)
        OR (origin_type IS NOT NULL AND origin_id IS NOT NULL AND origin_code IS NOT NULL AND btrim(origin_code) <> '')
    );

ALTER TABLE stock_movement
    ADD COLUMN origin_type origin_type,
    ADD COLUMN origin_id uuid,
    ADD COLUMN origin_code varchar(64),
    ADD CONSTRAINT ck_stock_movement_origin_complete CHECK (
        (origin_type IS NULL AND origin_id IS NULL AND origin_code IS NULL)
        OR (origin_type IS NOT NULL AND origin_id IS NOT NULL AND origin_code IS NOT NULL AND btrim(origin_code) <> '')
    );

-- La gemela de Envers: las mismas columnas, anulables y sin restricciones, y el MISMO tipo enum que la
-- tabla base (Envers copia el mapeo NAMED_ENUM; con varchar, ddl-auto: validate no arranca).
-- stock_movement no se audita: no tiene gemela.
ALTER TABLE reservation_aud
    ADD COLUMN origin_type origin_type,
    ADD COLUMN origin_id uuid,
    ADD COLUMN origin_code varchar(64);

-- El filtro originCode de GET /reservations y de GET /movements: el codigo exacto, con cada lista en
-- su orden (reserved_at DESC / occurred_at DESC, y el id para desempatar), como el del usuario del
-- libro (V14). Parciales: casi todo lo anterior, y todo lo que no viene de una orden o de un parte
-- (entradas, ajustes, transferencias), no tiene origen y no ocupa sitio en ellos.
--
-- Medido con EXPLAIN (ANALYZE) sobre 3 M de apuntes (uno de cada tres con origen) y 600 000 reservas
-- (la mitad con origen), 50 000 codigos distintos, primera pagina / recuento:
--   el libro de una orden:      153 / 152 ms (recorre el libro, en paralelo) -> 0,14 / 0,06 ms
--   las reservas de una orden:   65 ms -> 0,06 ms
--   un codigo que no es de nadie: 156 y 56 ms -> 0,02 ms
--
-- Sin CONCURRENTLY: Flyway corre la migracion en una transaccion, y recien anadida la columna los dos
-- indices nacen vacios (ninguna fila tiene origen todavia), asi que no hay nada que recorrer mas que
-- la tabla una vez. Sobre una ya muy grande, crea antes las columnas y los indices a mano y con el
-- mismo nombre.
CREATE INDEX IF NOT EXISTS idx_reservation_origin_code_reserved_at
    ON reservation (origin_code, reserved_at DESC, id)
    WHERE origin_code IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_stock_movement_origin_code_occurred_at
    ON stock_movement (origin_code, occurred_at DESC, id)
    WHERE origin_code IS NOT NULL;
