# REST API

Every resource lives under `/api/v1/inventory`. The tables below are the complete surface; for
request and response bodies, field-by-field, see `frontend-api-guide.md`. Runnable examples are in
`http/inventory-api.http` and `postman/`, and the generated contract is at `/v3/api-docs` with
Swagger UI at `/swagger-ui.html`.

## Conventions

- **Paging.** Every collection endpoint takes `page`, `size` (default 20) and `sort` (e.g.
  `sort=code,asc`) and answers with a `PageResponse`: `content` plus a `page` block.
- **Text search.** The five catalogue lists (`/materials`, `/warehouses`, `/suppliers`,
  `/projects`, `/assemblies`) take an optional `search`: a case-insensitive *contains* on the code
  **or** the name, combined (AND) with the other filters of the list. A blank `search` is ignored.
- **Time.** All timestamps are ISO-8601 instants in UTC (`2026-08-01T00:00:00Z`). The `dateFrom` and
  `dateTo` filters are inclusive.
- **Paging errors.** `sort` takes attributes of the listed entity (`code`, `occurredAt`,
  `material.code`...). Anything else — a name the entity does not have, something only the response
  computes (`signedQuantity`), a derived flag that is not a column (`active` of a reservation) — is
  `400 REQ-400` with a `validationErrors` entry on `sort`, never a `500`. A `page` or `size` that is
  not a number is not an error: the default is used.
- **Blank text.** A blank `externalReference` (`""`, only spaces) on any movement request means "no
  reference" and is stored as `null`; a non-blank one is stored as sent.
- **Errors.** Every failure is an `ApiErrorResponse` from `GlobalExceptionHandler`
  (`timestamp`, `status`, `error`, `message`, `path`, `method`, `errorCode`, `correlationId`,
  `validationErrors[{field, message}]`), always JSON. `409` and `422` are kept apart on purpose:
  `409` says the warehouse cannot give you what you asked for, `422` says the operation itself does
  not make sense. A `500` is only a fault of the service, and its message never says what failed.

  | Status | `errorCode` | When |
  |---|---|---|
  | `400` | `REQ-VALIDATION` | The body or a parameter fails Bean Validation; one `validationErrors` entry per field. |
  | `400` | `REQ-400` | The body is missing or cannot be read; a path or query parameter is of the wrong type (an id that is not a UUID, an unknown enum value, a date that is not ISO-8601); a required parameter or header is missing; `sort` names something the list cannot be sorted by. `validationErrors` names the parameter. |
  | `400` | `VAL-001` | A value the service itself refuses (a malformed `Idempotency-Key`). |
  | `401` | `AUTH-401` | No valid token. |
  | `403` | `AUTH-403` | The token lacks the role. |
  | `404` | `MAT-404`, `WH-404`, `SUP-404`, `PRJ-404`, `ASM-404`, `RES-404`, `STK-404` | The resource does not exist. |
  | `404` | `HTTP-404` | The route does not exist. |
  | `405` | `REQ-405` | The resource exists but not for that method (a `DELETE` on a catalogue, a `PATCH` where only `PUT` exists); the `Allow` header lists the ones it has. |
  | `406` | `REQ-406` | The `Accept` header admits nothing but something other than JSON. |
  | `409` | `MAT-409`, `WH-409`, `SUP-409`, `PRJ-409`, `ASM-409` | Duplicate business code, also when two creates of the same code arrive at once and the second one is stopped by the unique key. |
  | `409` | `APP-409` | Any other unique key hit by a concurrent write. A violation that is not of a unique key stays a `500`. |
  | `409` | `STK-001` | Insufficient stock. |
  | `409` | `IDEM-001` | An `Idempotency-Key` reused with another body. |
  | `415` | `REQ-415` | The body is not `application/json`. |
  | `422` | `RES-001`, `ASM-001`, `WH-001`, `STK-002`, `PRJ-001`, `BUS-001` | A domain rule was violated (reservation, assembly, warehouse, movement, project). |
  | other `4xx` | `REQ-<status>` | Any other request error Spring MVC reports by itself (for instance `413`). |
  | `503` | `APP-503` | No database connection was free within `spring.datasource.hikari.connection-timeout` (`DATABASE_POOL_CONNECTION_TIMEOUT`, 10000 ms, below the gateway's 15 s read timeout), or the database does not answer. Transient: the `Retry-After` header says when to try again, and nothing was written. |
  | `500` | `APP-500` | Anything else. |
- **Idempotent writes.** `POST /reservations` and `POST /movements/outputs` take an optional
  `Idempotency-Key` header: 1 to 255 visible ASCII characters, chosen by the client (a UUID, or a key
  built from the client's own ids). A request that comes back with the same key and the same body
  writes nothing and answers `201` with what the first one created, as it is now — even when the
  stock it took is no longer there, so a retry after a timeout never reserves or takes the material
  out twice. The body is compared except its date: `reservedAt` and `occurredAt` do not count, so a
  client that stamps each attempt with its own time is still sending the same request, and the first
  one's date stands. **`origin` does not count either**: a request left in doubt by a client that did
  not send it yet, repeated with the same key once that client sends it, answers what the first one
  created (as it was created, without an origin), not `409 IDEM-001`. The same key with any other difference is `409 IDEM-001` and writes nothing; a
  malformed key is `400 VAL-001`. Keys belong to the authenticated caller and to the operation: another
  client, or the same key on the other endpoint, is a different request. A write that fails
  (`409 STK-001`, `422`...) does not consume its key, so the retry runs as a first request. A key is
  remembered for 30 days after its first use (`app.idempotency.retention`); a retry after that is a
  new request, so retry within that window. Without the header, both endpoints behave as always.
- **Origin.** `POST /reservations` and `POST /movements/outputs` take an optional
  `"origin": {"type": "MAINTENANCE_ORDER", "id": "<uuid>", "code": "MO-000001"}`: the maintenance
  order (`MAINTENANCE_ORDER`) or the production report (`PRODUCTION_REPORT`) the reservation or the
  output comes from, with its id in its own service and its code (64 characters at most, stored
  trimmed). The three go together or `origin` is not sent: with `origin` present and one of them
  missing or blank it is `400 REQ-VALIDATION` on `origin.type`, `origin.id` or `origin.code`; a `type`
  that does not exist is `400 REQ-400`. The reservation (`ReservationResponse`, also inside
  `/revisions`) and the movement (`StockMovementResponse`) return `origin` with the same shape, or
  `null` when there is none; a version of this service before `V15` does not send the key, and clients
  read both the same. The output that consumes a reservation carries **the reservation's origin**
  (`POST /reservations/{id}/consume`, or an output with `reservationId`); the one of the output
  request stands only when the reservation has none. `PUT /reservations/{id}` neither takes it nor
  changes it. What was written before has no origin; a movement still shows its `externalReference`.
  The published events do not carry it.
- **Security.** All of it needs a Keycloak token. `GET` and `HEAD` need `STOCK_READ`; `POST`, `PUT`
  and `PATCH` need `STOCK_WRITE`; `DELETE` needs `STOCK_DELETE`. Posting an adjustment needs
  `STOCK_ADJUST` **on top of** `STOCK_WRITE`, because it is the one write that moves the balance with
  no counterpart document behind it.
- **There is no `DELETE` for master data.** Materials, suppliers, warehouses, projects and assemblies
  are retired by setting `active` to `false` through their `PUT`. Their ids are referenced by
  `stock_movement` and `reservation` with `on delete restrict`, so a real delete would either fail or
  take history with it.

## Materials

| Method | Path | Notes |
| --- | --- | --- |
| `POST` | `/materials` | `201` with `Location`. |
| `PUT` | `/materials/{id}` | Full replacement, including `active`. |
| `GET` | `/materials/{id}` | |
| `GET` | `/materials` | `search`, `code`, `name`, `active`, `warehouseId`, `belowMinimum` — all optional. |
| `GET` | `/materials/low-stock` | Optional `warehouseId`; omit it for stock across all warehouses. Shorthand for the search above with `active=true` and `belowMinimum=true`. |
| `GET` | `/materials/{id}/stock` | Optional `warehouseId`; omit it for the global figure. Returns physical, reserved and available, plus whether it is below its minimum. |
| `GET` | `/materials/{id}/movements` | The ledger for this material: `warehouseId`, `dateFrom`, `dateTo`, `user` (the exact username, as in `/movements`). |
| `GET` | `/materials/{id}/revisions` | Change history, newest revision first. |

## Warehouses

| Method | Path | Notes |
| --- | --- | --- |
| `POST` | `/warehouses` | |
| `PUT` | `/warehouses/{id}` | |
| `GET` | `/warehouses/{id}` | |
| `GET` | `/warehouses` | `search`, `active` — both optional. |
| `GET` | `/warehouses/{id}/inventory` | Requires `materialId`. One material's stock in this warehouse. |
| `POST` | `/warehouses/transfers` | The same operation as `POST /movements/transfers`, under the warehouse resource. |
| `GET` | `/warehouses/{id}/revisions` | |

## Stock movements

The ledger is append-only: there is no `PUT` and no `DELETE`. A mistake is corrected with an
adjustment, which leaves both rows visible.

| Method | Path | Notes |
| --- | --- | --- |
| `POST` | `/movements/entries` | Material into a warehouse. Optional `supplierId`. |
| `POST` | `/movements/outputs` | Material out. Optional `projectId`; with a `reservationId` the movement consumes that reservation, and the quantity has to match it exactly. Optional `origin` and `Idempotency-Key` (see Conventions). |
| `POST` | `/movements/adjustments` | `direction` is `POSITIVE` or `NEGATIVE`. Needs `STOCK_ADJUST`. |
| `POST` | `/movements/transfers` | Between two warehouses. Answers `201` with **two** movements, the outgoing and the incoming one, linked by `related_movement_id`. |
| `GET` | `/movements/{id}` | |
| `GET` | `/movements` | `movementType`, `warehouseId`, `projectId`, `materialId`, `dateFrom`, `dateTo`, `user`, `originCode`. **`originCode` is the exact code** of the order or the report the movement comes from (`MO-000001`): trimmed, case-sensitive, no wildcards, blank does not filter; a movement without an origin matches no code. **`user` is the exact username** that registered the movement, as it reads in `audit.createdBy` (the `preferred_username` of the token: `almacen.operario`, `service-account-mto-maintenance-svc`; or `system` / `unknown`): trimmed, **case-sensitive**, no wildcards. A piece of a name (`operario`) or another case (`Almacen.Operario`) returns an empty page; blank does not filter. Until `V14` it was a case-insensitive "contains", which no index could serve and read the whole ledger on every page. |

## Reservations

| Method | Path | Notes |
| --- | --- | --- |
| `POST` | `/reservations` | Only reduces availability while `ACTIVE`. Optional `origin` and `Idempotency-Key` (see Conventions). |
| `PUT` | `/reservations/{id}` | Warehouse, project and quantity. Only on an `ACTIVE` reservation. The origin stays as it was created. |
| `DELETE` | `/reservations/{id}` | Cancels it — `CANCELLED`. Returns the reservation, not `204`. Needs `STOCK_DELETE`. |
| `POST` | `/reservations/{id}/release` | Gives the stock back without it leaving — `RELEASED`. |
| `POST` | `/reservations/{id}/consume` | The material left against it — `CONSUMED`. Writes the reservation's `OUTPUT` to the ledger (material, warehouse, project and quantity, with the reservation and its origin, without reference or notes). For a reference or notes, register `POST /movements/outputs` with the `reservationId` instead. |
| `GET` | `/reservations/{id}` | |
| `GET` | `/reservations` | `warehouseId`, `status`, `projectId`, `materialId`, `originCode` (the exact code of the order or the report, as in `/movements`). |
| `GET` | `/reservations/{id}/revisions` | |

`DELETE` and the two `POST`s all end the reservation and all free the reserved quantity; they differ
in what happened, which is what the history is for. Only `consume` also lowers physical stock, and it
does so through the ledger: one `OUTPUT` with the reservation, the same row an output against the
reservation writes, so the ledger and the balance keep adding up. Until V11 `consume` lowered the
balance without that row; the migration wrote the one missing for every reservation consumed before.

## Assemblies

An assembly is a virtual product defined by its bill of materials. It never has stock of its own.

| Method | Path | Notes |
| --- | --- | --- |
| `POST` | `/assemblies` | Must carry at least one BOM component, and a material at most once (`400` `REQ-VALIDATION` on `components`). |
| `PUT` | `/assemblies/{id}` | Replaces the BOM as well, with the whole list sent, matched by material: the line of a material that stays keeps its `id` and changes only its quantity, the line of a material left out is removed, and a new material gets a new line. Same rules as the create. |
| `GET` | `/assemblies/{id}` | |
| `GET` | `/assemblies` | `search`, `code`, `name`, `active`. |
| `GET` | `/assemblies/{id}/availability` | Requires `warehouseId`. How many could be built right now from component stock, and which component is the limiting one. |
| `GET` | `/assemblies/{id}/production-capacity` | The same response, under the ERP term. |
| `GET` | `/assemblies/{id}/revisions` | Adding or removing a BOM line revises the assembly too. Changing only the quantity of a line that stays revises that line, not the assembly, so it does not show here. |

## Suppliers

| Method | Path | Notes |
| --- | --- | --- |
| `POST` | `/suppliers` | |
| `PUT` | `/suppliers/{id}` | |
| `GET` | `/suppliers/{id}` | |
| `GET` | `/suppliers` | `search`, `active` — both optional. |
| `GET` | `/suppliers/{id}/revisions` | |

## Projects

| Method | Path | Notes |
| --- | --- | --- |
| `POST` | `/projects` | |
| `PUT` | `/projects/{id}` | Refused with `422` `PRJ-001` when the project is synchronized from master data: its source owns it and the next event would overwrite the change. |
| `GET` | `/projects/{id}` | |
| `GET` | `/projects` | `search`, `active` — both optional. |
| `GET` | `/projects/{id}/revisions` | Covers the REST path only — a project synchronized from an execution package leaves no revision. See the `Project` gap in `07-auditing.md`. |

A project can also arrive from `mto-configuration` as an execution package, in which case nothing
creates it through this API. See `06-messaging.md`. The response says so: `sourceService`
(`mto-configuration`, or `null` for a project created here) and `synchronizedFromMasterData`, the
same fact as a flag, so a client can show those projects read-only instead of discovering the
`422` on save.

## Change history

`GET /api/v1/inventory/<resource>/{id}/revisions` on materials, suppliers, warehouses, projects,
assemblies and reservations. It is `/revisions` and not `/history` because `/movements` already means
the stock ledger, and the two answer different questions: the ledger says what moved, the revisions
say who changed the record and what it said before. Details in `07-auditing.md`.

## Outside the API prefix

`/actuator/health` and `/actuator/info` are open, for the orchestrator's probes. The rest of Actuator
needs `OPS_METRICS`, and the endpoints that change something need `OPS_WRITE`. `/swagger-ui.html` and
`/v3/api-docs` are only exposed where the configuration says so: in a deployed environment the
generated contract is the best possible map for anyone looking for a way in.
