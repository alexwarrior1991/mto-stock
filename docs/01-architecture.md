# Architecture

Three layers, plus the wiring, each with its own package root under `com.alejandro.mtostock`. The
split is by **distance from the outside world**, not by technical role: a `Material` record that
knows nothing of JPA, the use cases that orchestrate it, and the frameworks that carry it in and out.

```
domain/
  model/                       Java records. No JPA, no Spring, no annotations.
application/
  dto/                         What crosses the API boundary, and nothing else.
  service/ + service/impl/     Use cases. Public interface, package-private impl.
  mapper/                      MapStruct: DTO ↔ domain ↔ entity.
  exception/                   Domain and business errors.
infrastructure/
  persistence/entity/          JPA @Entity.
  persistence/repository/      Spring Data + native SQL where correctness needs it.
  persistence/specification/   Composable filters for search endpoints.
  persistence/audit/           The Envers revision entity and its listener.
  messaging/rabbitmq/          Contract names, headers and the consumer; the names of the own exchange.
  messaging/outbox/            The outbox that publishes the own events (a copy of mto-configuration's).
  web/controller/              REST.
  web/exception/               GlobalExceptionHandler.
configuration/                 Wiring, not business: cache, messaging, rabbitmq, outbox, security.
```

**`domain/model` and `infrastructure/persistence/entity` share class names on purpose.** Both hold a
`Material`, a `Warehouse`, an `Assembly`, a `Reservation`. One is the domain rule, the other is the
row. Always read the import before touching one of them.

## Rules

- **Clean Architecture, in the direction of the arrows.** `domain` depends on nothing. `application`
  depends on `domain`. `infrastructure` depends on both. Nothing points the other way.
- **Constructor injection**, through Lombok's `@RequiredArgsConstructor`. No field injection, and no
  `@Autowired` on a field outside tests.
- **Service impls are package-private** behind a public interface. What is not part of the contract
  cannot be reached from another package by accident.
- **DTOs only across the API.** A JPA entity is never a request or a response body.
- **MapStruct for every mapping.** `EntityReferenceFactory` supplies id-only entity references for
  relationship fields, so a mapping never loads an association it does not need.
- **Bean Validation on the DTO**, business rules in the service. The first says the request is
  well-formed; the second says the operation makes sense.
- **One global exception handler.** Every error leaves as an `ApiErrorResponse`; see `04-rest-api.md`
  for the status each exception maps to.
- **Flyway for every schema change.** Hibernate runs `ddl-auto: validate` in all three profiles, so
  an entity annotation on its own changes nothing and breaks the boot instead.
- **SLF4J**, with the payload of a master data event at `DEBUG` and never at `INFO`: this service
  does not know what the publisher put inside it.
- **OpenAPI** on every endpoint, and pagination and filtering on every collection.

## Where correctness beats the layering

Two places write with native SQL through the repository instead of loading an entity and saving it,
and they are not shortcuts:

- `InventoryBalanceRepository` — stock is moved with a conditional `UPDATE ... WHERE` whose row count
  is the answer. A read-then-write lets two concurrent operations both pass a check in Java and
  overdraw the same stock.
- `ProjectRepository` — the master data watermark is compared inside the `where` of the writing
  statement. Between a `select` and an `update` fit two deliveries of the same event.

The cost is paid knowingly: Envers cannot see a native write, which is why `InventoryBalance` is not
audited and why a `project` synchronized from an event leaves no revision. Both are recorded in
`07-auditing.md`.

## Threads

Virtual threads (`spring.threads.virtual.enabled`, `SPRING_THREADS_VIRTUAL_ENABLED`, `true` by
default) for Tomcat's requests (`tomcat-handler-N`), the `@Scheduled` jobs and the RabbitMQ consumer
(`rabbit-simple-N`). The `outbox-dispatch` thread stays a single platform thread on purpose:
`OutboxDispatchTrigger` coalesces wake-ups on it.

The `@Scheduled` jobs (the outbox relay tick, its metrics and its purge, all fixed-delay, and the
daily idempotency purge, a cron) run on a pool of their own, `SchedulingConfiguration`:
`spring.task.scheduling.pool.size` threads (`SPRING_TASK_SCHEDULING_POOL_SIZE`, 4 by default),
virtual or not. Boot's own scheduler puts them in a queue: with virtual threads its
`SimpleAsyncTaskScheduler` runs every fixed-delay job on its single scheduling thread, and without
them its pool has one thread unless a size is set, so a relay waiting for the database or the broker
held the purge and the metrics back, and a long purge held the relay. A job still never overlaps
itself (the next delay counts from the end of the previous run); the others no longer wait for it.

A single request is no faster; what changes is how many can wait at once without an OS thread each.
The limit is the connection pool (`DATABASE_POOL_MAX_SIZE`, 10 by default), and the pools of every
service share the `max_connections` (100) of the PostgreSQL of `mto-platform`. A request keeps its
connection while it waits on the material row lock or on the unique index of an idempotency key.
A request waits at most `spring.datasource.hikari.connection-timeout`
(`DATABASE_POOL_CONNECTION_TIMEOUT`, 10000 ms, below the gateway's 15 s read timeout) for a
connection: past it, 503 `APP-503` with `Retry-After`, instead of waiting, and committing, after the
gateway has answered 504 for it (Hikari's default is 30 s).

## Waiting for others and its deadlines

Nothing waits longer than the gateway (15 s) for something outside the request:

| Wait | Limit | Property (variable) |
|---|---|---|
| The JWK Set the JWTs are validated with (lazy, cached by Spring Security) | connect 2 s, read 3 s (Spring Security's default is 30 s + 30 s) | `app.keycloak.http.jwk-set-connect-timeout`, `jwk-set-read-timeout` (`KEYCLOAK_JWK_SET_*`) |
| A connection of the pool | 10 s, then 503 `APP-503` | `spring.datasource.hikari.connection-timeout` (`DATABASE_POOL_CONNECTION_TIMEOUT`) |
| Opening the connection to RabbitMQ | 5 s (the RabbitMQ client's default is 60 s; its AMQP handshake with a broker that accepts and does not answer is cut at 10 s by the client itself) | `spring.rabbitmq.connection-timeout` (`SPRING_RABBITMQ_CONNECTION_TIMEOUT`) |
| Redis (the master data cache) | connect 500 ms, each command 500 ms (Lettuce's defaults are 10 s and 60 s); past either, `LoggingCacheErrorHandler` logs it and the request is served from the database | `spring.data.redis.connect-timeout`, `spring.data.redis.timeout` (`SPRING_DATA_REDIS_CONNECT_TIMEOUT`, `SPRING_DATA_REDIS_TIMEOUT`) |

`KeycloakHttpClients` builds the JWK Set client as Spring Security builds its default (the same
`RestTemplate`) with the timeouts added, and `KeycloakHttpProperties` refuses to start with one that
is zero. A JWK Set that cannot be downloaded is a 401 for that request, as before, only sooner:
Spring Security's `withJwkSetUri` builder does not expose Nimbus's outage tolerance (serving the
cached set while Keycloak is down), so there is none. This service asks for no token of its own: it
calls nobody.

No global `lock_timeout`, on purpose. The waits on row locks here are part of the rules: an output
locks the material row so that exactly one of two concurrent ones sees the crossing below the
minimum, a transition of a reservation locks its row so that the second one fails its active check
instead of releasing twice, and a retry with the same `Idempotency-Key` waits on the unique index
until the first request ends, to answer what it did. A global timeout would turn a write that queued
behind another into an error the client has to repeat, and the outbox and the inbox already claim
with `skip locked`. What bounds a request is the connection timeout above and the gateway.

## Related documents

`02-domain-model.md` for the entities and the stock rule, `03-database.md` for the schema,
`04-rest-api.md` for the endpoints, `06-messaging.md` for the event channel, `07-auditing.md` for the
two audit layers. `CLAUDE.md` at the repository root is the short version of all of it.
