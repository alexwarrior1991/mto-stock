# Domain Model

## Entities

| Entity | What it is |
| --- | --- |
| `Material` | A component in the catalogue. Owns no stock columns. |
| `Supplier` | Who a stock entry came from. |
| `Warehouse` | A physical or logical storage location. |
| `Project` | What material is reserved and consumed for. Can be created through the API or synchronized from an execution package in `mto-configuration`; a synchronized project is owned by its source, so the API exposes `sourceService` and refuses to edit it. |
| `Assembly` | A **virtual** product: a catenary set that is never assembled in the warehouse. Has no stock of its own. |
| `AssemblyComponent` | One BOM line: this assembly needs this quantity of this material. |
| `StockMovement` | One signed row of the append-only ledger. Every inventory change is one of these. |
| `Reservation` | A positive quantity of a material held in a warehouse for a project. |
| `InventoryBalance` | The current-stock projection, derived from the two above. Not a business concept — see below. |
| `InboxMessage` | A master data message that arrived, and what was done with it. Not part of the inventory model at all. |

The framework-free records live in `domain/model`; the JPA classes in
`infrastructure/persistence/entity` **share their names**, so always read the import.

## Stock

Stock is never a column on `material` or `warehouse`. It is what the ledger adds up to:

```
physical = Entries + PositiveAdjustments + IncomingTransfers
         − Outputs − NegativeAdjustments − OutgoingTransfers

reserved = Σ quantity of the ACTIVE reservations
available = physical − reserved
```

Only `ACTIVE` reservations reduce availability. A reservation that is `RELEASED` or `CANCELLED` gives
the quantity back; one that is `CONSUMED` means the material actually left, so it lowers `physical`
too — through the ledger, like any material that leaves. Consuming writes the reservation's `OUTPUT`
either way: `POST /reservations/{id}/consume` writes it without reference or notes, and an output
registered against the reservation is that row. `ReservationEngine.consume` only moves the balance;
whoever calls it writes the row in the same transaction. Until V11 `/consume` lowered the balance
without the row, so the sum above stopped adding up; the migration wrote the missing outputs.

A reservation leaves `ACTIVE` once. Every transition (update, cancel, release, consume, and an output
registered against it) locks the reservation row before reading it (`select ... for update`), so two
of them at the same time run one after the other and the second is a 422 `RES-001` instead of a second
subtraction from `reserved`. Lock order: reservation, then material, then `inventory_balance`. An
update follows it as one balance operation (`InventoryBalanceService.moveReserved`): it locks the
material first (the old and the new one, in id order, if it changes) and only then writes the
balance — the difference on the same row, or a release on the old row and a reservation on the new
one, which is still refused with 409 `STK-001` when the destination has no available. It publishes
`material.below-minimum` only if the whole update takes the material's total available across its
minimum: the same or a lower quantity, or another warehouse, never does.

**Where it comes from.** A reservation and a movement may carry an *origin*: the maintenance order of
`mto-maintenance` (`MAINTENANCE_ORDER`, `MO-000001`) or the daily production report of
`mto-production` (`PRODUCTION_REPORT`, `PR-000001`) that asked for it — its kind, its id in its own
service (what a web app links to) and its code (what a person reads and filters by). It is optional as
a whole and goes whole: the three or none (400 on the request, a `CHECK` on both tables). It is set
when the reservation or the output is created (`POST /reservations`, `POST /movements/outputs`) and
never changes afterwards: `PUT /reservations/{id}` does not take it and the engine does not touch it.
**The output that consumes a reservation inherits the reservation's origin**, on both paths
(`/consume` and an output with `reservationId`); the origin of the output request stands only when the
reservation has none. Nothing is invented for what existed before `V15`: old reservations and
movements have no origin, and a movement keeps showing its `externalReference`, which still carries
the code as free text. The id is another service's: no foreign key, and nothing here checks it exists.

**That sum is not recomputed on every read.** `inventory_balance` holds it per material/warehouse
pair, and every movement or reservation updates it in the same transaction that writes the row. It is
a cache with a check constraint, not a second truth: the migration that created it rebuilt it from
`stock_movement` and the active reservations, and it can be rebuilt from them again. The ledger stays
the thing that is right; the projection is the thing that is fast. See `03-database.md`.

## Assemblies

An assembly has no stock and never will. Asking how many can be produced is a question about its
components, answered on demand:

```
producible = min over BOM lines of ⌊ available(component) / quantity per assembly ⌋
```

The limiting component is the one whose figure equals that minimum — which is the part worth showing
on screen, because it is what has to be bought. `BOMCalculationService` computes both.

The BOM is keyed by material: a material appears once, with its quantity per assembly
(`uq_assembly_component_assembly_material`; a request that repeats one is refused before reaching it).
An update sends the whole list and it replaces the old one matched by material: the line of a
material that stays keeps its identity and only its quantity changes, a material left out loses its
line, and a new one gets a new line. A line is never deleted and inserted again for the same
material.

## Multi-warehouse

Every stock figure is per material **and** warehouse; ask without a warehouse and the answer is the
sum across all of them. A transfer between warehouses is not a third kind of operation: it is two
linked ledger rows, one outgoing and one incoming, written in one transaction.
