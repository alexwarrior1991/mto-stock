-- El libro de un usuario. El filtro `user` de GET /movements y de GET /materials/{id}/movements deja
-- de ser un trozo de texto sin mayusculas (lower(created_by) like '%x%', que ningun indice normal
-- sirve) y pasa a ser el nombre de usuario exacto, tal como esta guardado en created_by.
--
-- Medido con EXPLAIN (ANALYZE) sobre 3 M de apuntes, primera pagina / pagina 500 / recuento:
--   un usuario con 600 apuntes: 440 / 403 / 449 ms -> 0,3 / 3,8 / 0,2 ms
--   uno frecuente (2,8 %):       19 / 514 / 487 ms -> 0,6 / 65 / 27 ms
--   un texto que no es de nadie: 3 048 / 419 / 502 ms -> 0,1 ms
-- Sin el indice, la coincidencia exacta sola seguia leyendo el libro (130-360 ms).
--
-- Sin CONCURRENTLY: Flyway corre la migracion en una transaccion y hoy la tabla es pequena. Sobre una
-- ya grande (177 MB de indice con 3 M de apuntes, unos segundos), crea antes el indice a mano con
-- CREATE INDEX CONCURRENTLY y el mismo nombre, y esta migracion (IF NOT EXISTS) ya no hara nada.

CREATE INDEX IF NOT EXISTS idx_stock_movement_created_by_occurred_at
    ON stock_movement (created_by, occurred_at DESC, id);
