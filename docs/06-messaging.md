# Messaging

`mto-stock` **consumes** the master data change events that `mto-configuration` publishes to
RabbitMQ, and **publishes** its own events (a material that falls below its minimum, a reservation
cancelled or released, an inventory adjustment) for `mto-notification`. The two channels are
separate: the master-data contract is owned by `mto-configuration` and mirrored here in
`application/dto/messaging`; the own-events contract is owned by this repository and documented in
[Published events](#published-events).

## Consumed: master data from `mto-configuration`

Every message is logged, recorded in the inbox and then routed by entity name to the
`MasterDataEntityHandler` that claims it. Of the nine entities the publisher sends today, **one has
a handler**: `execution-package`, which keeps a `project` in step with it — see
[`execution-package` → `project`](#execution-package--project). The other eight describe the railway
infrastructure, have no equivalent in a warehouse, and are logged and skipped on purpose; adding a handler
for one of them is [a `@Service` and nothing else](#adding-another-handler).

## The contract

`mto-configuration` publishes with a transactional outbox and a relay that waits for the broker's
publisher confirms. Every message is a JSON envelope (`AsynchronousMessage`) carrying the business
payload (`MasterDataChangedEvent`) in `data`:

```json
{
  "operationId": "0f8b1f4c-3f6a-4a6d-9a2a-1c9f5f6f2b10",
  "referenceId": "station-42",
  "origin": "mto-configuration",
  "creationDate": "2026-09-01T10:15:30Z",
  "eventType": "MASTER_DATA_STATION_UPDATED",
  "data": {
    "entityName": "station",
    "entityId": "42",
    "operation": "UPDATED",
    "values": { "code": "BCN-SANTS", "name": "Barcelona Sants", "kp": 3.75 }
  },
  "messageHash": "9f2c1b0d…"
}
```

`values` is an open map on purpose: the publisher sends master data for very different entities
through a single message type. Translating it into this domain's types is the handler's job, not the
transport's.

Each message also carries AMQP headers, mirrored in `MasterDataMessageHeaders`:

| Header | What it is for |
| --- | --- |
| `eventType` | Same value as in the payload, so a router does not need to open the body |
| `aggregateType`, `aggregateId` | Entity and id that changed |
| `sequenceNumber` | Per-aggregate order. Delivery is *at-least-once* and a redrive can replay something older |
| `messageSignature`, `messageSignatureAlgorithm` | Signature over the bytes actually delivered — the only integrity check a consumer can redo, verified before the message is used |

`messageHash` inside the payload is **not** a signature: the publisher computes it on the object
before serializing, so verifying it would mean deserializing and re-serializing, and that round trip
does not preserve identity (a `BigDecimal` of `1.50` comes back as `1.5`). The header is what gets
verified — see *Integrity* below.

## Topology

| Object | Name | Owner |
| --- | --- | --- |
| Exchange | `mto.master-data.exchange` (topic, durable) | `mto-configuration` |
| Routing key | `mto.master-data.#` | `mto-configuration` |
| Queue | `mto.stock.master-data.queue` (durable; classic, or quorum with `APP_RABBITMQ_QUEUES_TYPE`) | `mto-stock` |
| Dead letter exchange | `mto.stock.master-data.queue.dlx` (direct, durable) | `mto-stock` |
| Dead letter queue | `mto.stock.master-data.queue.dlq` (durable, the type of its queue) | `mto-stock` |
| Dead letter routing key | `mto.stock.master-data.queue.dlq` | `mto-stock` |

Real routing keys are `mto.master-data.<entity>.<created|updated|deleted>`; this service binds the
full pattern because filtering per entity in the broker would mean redeclaring bindings every time
`mto-configuration`'s domain grows.

Two rules matter when changing any of this:

- **A queue belongs to whoever consumes it.** `mto-stock` declares its own queue and DLQ, not the
  publisher, because the consumer is the one who knows what TTL, limit and queue type it needs.
- **Redeclaring the exchange is idempotent only if the attributes match exactly.** Any difference
  makes the broker answer `PRECONDITION_FAILED` and close the channel, leaving the queue and the
  binding undeclared — and without a binding nothing is routed, with no visible error after startup.

Queue arguments are immutable once the queue exists. To put limits on a live queue, use a broker
policy instead of adding arguments here.

**Classic or quorum.** `app.rabbitmq.queues.type` (`ConsumerQueueProperties`) says it for the queue
and its DLQ at once: `classic` by default and locally (one broker node), `quorum` where RabbitMQ runs
as a cluster, as on OpenShift (`APP_RABBITMQ_QUEUES_TYPE=quorum`), so that the queue survives the loss
of a node. With `classic` the queue is declared exactly as before, without `x-queue-type`: adding the
argument to a queue that already exists would be another declaration and the broker would refuse it.
A quorum queue carries `x-delivery-limit` (`app.rabbitmq.queues.delivery-limit`, 5): this consumer never
requeues (retries happen inside one delivery and then the message goes to the DLQ), so the broker's
count only grows when a message comes back unacknowledged because the consumer died or lost its
connection; five lets a couple of ordinary restarts through and stops the message that kills the
consumer every time. Its DLQ is quorum too, without a limit. Changing the type of an existing queue
means deleting it first (stop the consumer, let it drain, delete, redeploy).

## Configuration

| Variable | Default | What it does |
| --- | --- | --- |
| `SPRING_RABBITMQ_HOST` | `localhost` (`rabbitmq` in Compose) | Broker host |
| `SPRING_RABBITMQ_PORT` | `5672` | AMQP port |
| `SPRING_RABBITMQ_USERNAME` / `SPRING_RABBITMQ_PASSWORD` | `guest` / `guest` | Broker credentials. In `prod` they have no default: a missing value stops startup |
| `SPRING_RABBITMQ_VIRTUAL_HOST` | `/` | Virtual host |
| `SPRING_RABBITMQ_CONNECTION_TIMEOUT` | `5s` | How long opening the connection to the broker may take (the RabbitMQ client's default is 60 s) |
| `SPRING_RABBITMQ_LISTENER_PREFETCH` | `10` | Unacknowledged messages per consumer |
| `SPRING_RABBITMQ_LISTENER_CONCURRENCY` / `_MAX_CONCURRENCY` | `1` / `5` | Consumers per listener |
| `SPRING_RABBITMQ_LISTENER_MAX_RETRIES` | `3` | Attempts before the message goes to the DLQ |
| `APP_RABBITMQ_ENABLED` | `true` | Declares the topology **and** wires the consumer. `false` opens no connection at all |
| `APP_RABBITMQ_MASTER_DATA_LISTENER_ENABLED` | `true` | Only the consumer. `false` still declares the queue, which keeps collecting events |
| `APP_RABBITMQ_MASTER_DATA_EXCHANGE` | `mto.master-data.exchange` | Publisher's exchange |
| `APP_RABBITMQ_MASTER_DATA_QUEUE` | `mto.stock.master-data.queue` | This service's queue |
| `APP_RABBITMQ_MASTER_DATA_ROUTING_KEY` | `mto.master-data.#` | Binding pattern |
| `APP_RABBITMQ_MASTER_DATA_DEAD_LETTER_EXCHANGE` / `_QUEUE` / `_ROUTING_KEY` | `…queue.dlx` / `…queue.dlq` / `…queue.dlq` | Dead letter objects |
| `APP_RABBITMQ_QUEUES_TYPE` | `classic` | `classic` or `quorum`, for the queue and its DLQ (see *Topology*) |
| `APP_RABBITMQ_QUEUES_DELIVERY_LIMIT` | `5` | With `quorum`, unacknowledged deliveries after which a message goes to the DLQ |
| `MANAGEMENT_HEALTH_RABBIT_ENABLED` | `false` | Include the broker in `/actuator/health`. Off by default so a missing broker does not report the API as down |
| `MESSAGING_SIGNATURE_SECRET` | *(empty)* | Shared secret; **the same value** as in `mto-configuration`. Empty means plain SHA-256 |
| `MESSAGING_SIGNATURE_MODE` | `OPTIONAL` | `DISABLED`, `OPTIONAL` or `REQUIRED` — see *Integrity* |

### Turning the listener off

```bash
# The application starts without a broker: no topology, no consumer, no connection.
APP_RABBITMQ_ENABLED=false ./mvnw spring-boot:run

# The topology is declared but nothing is consumed: the queue collects events.
APP_RABBITMQ_MASTER_DATA_LISTENER_ENABLED=false ./mvnw spring-boot:run
```

`application-test.yml` sets `app.rabbitmq.enabled=false`, so the test suite never needs a broker.

## Running it locally

**There is one broker, and it lives in
[`mto-platform`](https://github.com/alexwarrior1991/mto-platform).**

This used to be the sharpest trap in the whole channel. Each repository brought up its own
RabbitMQ, so starting both stacks as they came meant `mto-configuration` published to one broker
and this service consumed from another. The exchange declared fine, the queue declared fine, the
consumer waited fine — and no message ever arrived. Nothing logged an error, because from each
side everything was working. It was documented here and left for the reader to avoid; now the
shared environment simply makes it impossible.

```bash
cd ../mto-platform
cp .env.example .env      # then edit the credentials
docker compose --profile all up -d
```

RabbitMQ publishes AMQP on `5672` and its management UI on `15672`, with the credentials in the
platform's `.env` (`RABBITMQ_USER` / `RABBITMQ_PASSWORD`). Both services connect with the same
user.

To publish a test message by hand, open <http://localhost:15672>, go to *Exchanges →
`mto.master-data.exchange` → Publish message*, set the routing key to
`mto.master-data.station.updated`, the `content_type` property to `application/json` and paste the
JSON from the contract section above. The application logs:

```
Master data message received: exchange=mto.master-data.exchange, routingKey=mto.master-data.station.updated, ...
Master data change received: eventType=MASTER_DATA_STATION_UPDATED, entity=station, entityId=42, operation=UPDATED, ...
```

## What is logged

Metadata goes to `INFO` and content to `DEBUG`. The `values` map is composed by
`mto-configuration` and this service cannot know what it contains; logging its values at `INFO`
would be deciding up front that nothing the publisher sends — now or when it adds new entities — is
sensitive. Field *names* do go to `INFO`: enough to see what is arriving, and not the data itself.
Set `LOGGING_LEVEL_APP=DEBUG` (the default in `dev`) to see full payloads.

Log lines carry the `traceId` and `spanId` of the trace the message belongs to, which is what lets a
consumed message be tied back to the HTTP request that originally caused it — see below.

## The trace crosses the queue

A queue is the easiest place for a distributed trace to break: the publisher finishes its request and
the consumer starts a fresh one minutes later, with nothing linking them.

It does not break here. `mto-configuration` writes `traceparent`/`tracestate` into the AMQP headers
when it publishes from its outbox, and this side continues that trace instead of opening a new one:

```yaml
spring:
  rabbitmq:
    listener:
      simple:
        observation-enabled: ${SPRING_RABBITMQ_LISTENER_OBSERVATION_ENABLED:true}
```

That property only takes effect because `masterDataRabbitListenerContainerFactory` runs through
`SimpleRabbitListenerContainerFactoryConfigurer`. A factory declared by hand that skips the
configurer silently discards the entire `spring.rabbitmq.listener.simple.*` block — retries, backoff
and this line alike — which is the same trap `RabbitMqConfiguration` already documents for
acknowledge-mode.

So an operation that starts as `POST /api/configuration/...` at the gateway and ends up changing a
`project` row here is **one** trace, queue hop included. See the *Distributed tracing* section of the
README for the collector and the sampling settings.

## Failures and the dead letter queue

| Failure | What happens |
| --- | --- |
| The body does not deserialize into the contract | The container rejects it; it goes to the DLQ |
| Envelope without `data` | `AmqpRejectAndDontRequeueException`: straight to the DLQ, no retries spent — rereading the same message would not change it |
| The handler throws | Retried with backoff (`3` attempts by default) and then sent to the DLQ |

A rejected message is never requeued. That is set in code, not in YAML, on purpose: with Spring
AMQP's default a failing message goes back to the head of the queue and is redelivered forever, the
consumer spins, the DLQ never receives anything and the channel stays stuck on the first bad message.

Unknown fields do not fail deserialization. The publisher can add fields to the message without
coordinating with each consumer, and rejecting them would send perfectly valid messages to the DLQ
on the day `mto-configuration` is deployed.

## Idempotency: the inbox

`mto-configuration` publishes with an outbox, which guarantees an event is delivered **at least
once**. The inbox is the other half of that pair on this side: it guarantees the event is **applied
exactly once**, no matter how many times the broker delivers it.

The protection lives in the database, not in the code — a unique constraint on
`(message_id, source_service)` in `inbox_message`. Anything in memory, or an "does it exist? then
insert", has a race between the check and the write through which two simultaneous deliveries both
run the work.

### The idempotency key

`operationId` from the envelope, falling back to the AMQP `message_id` header.

`operationId` identifies the operation that produced the event in `mto-configuration` and travels
inside the payload the outbox stored once, so every redelivery carries the same value. The AMQP
`message_id` is the id of that outbox row — equally stable — and is the safety net if the payload
contract ever changes.

A message with neither is rejected straight to the DLQ. Applying it anyway would be worse than
dropping it: with no stable identifier there is no way to recognise the next delivery of the same
event, and the exactly-once promise breaks silently just when someone has started relying on it.

`payload_hash` is stored too, but only as a correlation aid. It is never the key: the publisher
already emits stable identifiers, and a hash of the payload would turn two legitimately identical
events into a duplicate.

### The flow

```
message → [inbox: record + claim] → handler → [inbox: mark processed] → ack
                    │                   │
       already applied → skip → ack     └─ throws → rollback
                                             → record FAILED (own transaction)
                                             → rethrow → retry → DLQ
```

One transaction covers recording, claiming, the work and the "processed" mark: they commit together
or nothing commits. There is no state where the inbox says a message was applied but its effect was
rolled back.

| Situation | What happens |
| --- | --- |
| First delivery | Row inserted, claimed, handler runs, row marked `PROCESSED`, `processing_attempts` = 1, message acked |
| Redelivery of an applied message | The conditional claim matches no rows, the handler never runs, `processing_attempts` unchanged, message acked. A duplicate is **not** an error and must not reach the DLQ |
| Handler fails | The transaction rolls back, the failure is recorded in its own transaction (`FAILED` + reason + `processing_attempts` + 1), and the exception is rethrown so the container retries and finally dead-letters |
| Redelivery of a failed message | Claimed again — its status is not `PROCESSED` — attempts keeps climbing and the previous reason is cleared. If it now works, it ends `PROCESSED` |
| Row stuck in `PROCESSING` | Claimed again. That state never commits on the normal path, so finding one means the process died mid-flight, and re-running it is the only way the event ever gets applied |

### Two concurrent deliveries

PostgreSQL serialises them, at a different point depending on when they arrive:

- **A first delivery and its duplicate at the same time.** The second cannot see the row the first
  has inserted but not committed, so what stops it is not a row lock but the unique index: its
  `insert ... on conflict` waits there until the first transaction finishes. If that one committed,
  the claim then finds the message already applied and skips. If it rolled back, the second inserts
  and takes the work — so a failure of the first does not lose the event.
- **Later deliveries, with the row already committed.** The insert does nothing and the claim
  `update` takes the row lock; the second waits there and, once released, PostgreSQL re-evaluates
  the `where` against the new version, sees `PROCESSED` and matches no rows.

Either way the work runs exactly once.

### Why the failed state is written in a separate transaction

The attempt's transaction has to roll back when the work fails — otherwise a message would be marked
as applied while its effect was undone. But that same rollback also removes the inbox row, so
marking the failure inside that transaction would leave no trace: the message would reach the DLQ
and the table would not remember why. Hence `recordFailure`, with its own transaction, called
**after** the attempt has finished.

Calling it from inside would be worse than useless: the attempt's transaction holds the row locked
until it commits or rolls back, the new one would wait for that lock, and the first would be waiting
for the second to return. Nobody moves, and no deadlock detector sees it, because one of the two is
waiting on a method call rather than on a lock.

### Inbox and DLQ are not the same thing

The DLQ holds messages the broker could not get processed. The inbox records what this service has
actually applied. A message can be in both — dead-lettered after its retries and recorded as
`FAILED` with the reason — and each answers a different question: the DLQ says "this is pending",
the inbox says "this is what happened to it".

### The inbox forgets

Without a purge `inbox_message` only grows: a row per consumed event, with its JSON. `InboxPurgeService`
(`configuration/inbox`, `app.inbox.*`; the same piece as `mto-maintenance`) deletes once a day
(`app.inbox.purge.cron`, 03:43, on the pool of `SchedulingConfiguration`) the `PROCESSED` rows applied
more than `app.inbox.retention` ago (30 days, counted from `processed_at`) and the `FAILED` ones whose
last failure is older than `app.inbox.failed-retention` (90 days), in batches of 500 with `skip locked`,
each in its own transaction; `inbox.messages.purged{status}` counts them. The tests switch it off
(`app.inbox.purge.enabled=false`) and call it.

The row of an applied message is only needed while the message can come again with the same id: a
redelivery of the broker (seconds), a retry of the publisher's outbox (a bit over an hour) or something
requeued by hand from the DLQ (days). A republication carries a new id. **A purged message is a
forgotten one**: if it came again it would be applied as new, and what stops it then is not this table
but the sequence watermark inside the project's upsert and deactivation (`project.source_sequence_number`,
*Ordering* below), the only thing an event writes here; the other eight entities are ignored. A message
without a `sequenceNumber` has no such protection, as before the purge: it is applied and keeps the
stored watermark. `InboxMessageServiceImpl.process` inserts again when its claim finds no row (the
purge deleted it between the two statements): that delivery is the first one, not a duplicate.

### Payload

The `payload` column stores the JSON exactly as it arrived, character for character. It is `json`
and not `jsonb` on purpose: `jsonb` normalises on write — it reorders keys and collapses whitespace
— so what you read back is no longer what was received and its SHA-256 no longer matches
`payload_hash`. This table exists to answer "what exactly arrived", and fidelity is worth more here
than the `jsonb` operators, which nothing uses today: no query looks inside the payload. If one ever
needs to, an expression index over `payload::jsonb` or a generated column adds it without changing
what is stored.

## Routing, and where the business logic goes

`mto-configuration` publishes nine kinds of infrastructure master data, and this queue is bound to
`mto.master-data.#`, so all of them arrive:

| Entity name | What it is |
| --- | --- |
| `execution-package` | The work package: dates, length, company |
| `station` | Station, with its tracks, disconnectors and section insulators |
| `track` | Track, with its profiles |
| `profile` | The kilometre point where the catenary is supported: pole, foundation, anchorage |
| `cantilever` | Cantilever geometry: heights, stagger, arm angle |
| `steady-arm` | Steady arm |
| `disconnector` | Disconnector |
| `section-insulator` | Section insulator, with its kp, the two tracks it connects and the turnouts it sits on (`switches[]`) |
| `track-access-point` | Track access point (since `V28` of `mto-configuration`): where a vehicle gets onto a track, with its kp, kind, side and weight limits |

They describe the catenary being built, not materials or warehouses — there is no one-to-one
correspondence with anything in `mto-stock`. `DispatchingMasterDataEventHandler` therefore does not
decide anything: it looks at which entity changed and hands the message to the
`MasterDataEntityHandler` that claims it.

### `execution-package` → `project`

One handler is registered today, `ExecutionPackageMasterDataHandler`. An execution package is the
unit of work in `mto-configuration`, and a project is what materials are reserved and consumed
against here — the one entity of the nine with a real counterpart in this domain.

| Event | What happens |
| --- | --- |
| `CREATED` / `UPDATED` | The project is created or updated (one upsert; both operations take the same path, because an at-least-once redelivery of a `CREATED` must not fail) |
| `DELETED` | The project is **deactivated**, never deleted |

Any of the three is discarded if it arrives behind what was already applied — see *Ordering* below.

Only the name and the active flag are copied — all a `mto-stock` project can hold. The dates,
length, company, tracks and stations travel in the event and are dropped: giving them columns here
would duplicate `mto-configuration`'s model in a service that has no use for it. If they are ever
needed, they are in the payload the inbox keeps.

The project is matched on `(source_service, source_entity_id)`, not on its code. Those columns are
`NULL` for projects created through the API, which is what tells the two apart — a synchronized
project should not be edited by hand, since the next event overwrites it. The code is derived from
the source id (`EP-42`) because `project.code` is required and unique and the execution package
publishes none; deriving it keeps it stable across deliveries instead of tracking the name, which
does change. A code already taken by a hand-made project fails with an explanation rather than a
bare constraint violation.

Deletion deactivates because `reservation` and `stock_movement` reference `project` with
`on delete restrict`: a project with history could not be deleted anyway, and one without history
would take the record of why it existed with it. A deletion that matches no project is not an
error — the package may have been created and removed before this consumer existed.

**The other eight entities have no handler**, so their events are logged and ignored. What
`mto-stock` should do with a cantilever or a profile is a domain decision that has not been made
yet.

### Adding another handler

Create a `@Service` implementing `MasterDataEntityHandler`, the way
`ExecutionPackageMasterDataHandler` does:

```java
@Service
@RequiredArgsConstructor
class ExecutionPackageMasterDataHandler implements MasterDataEntityHandler {

    private final ProjectService projectService;

    @Override
    public String entityName() {
        return MasterDataEntityNames.EXECUTION_PACKAGE;
    }

    @Override
    public void onCreated(MasterDataChangedMessage message) {
        // message.data().values() carries the published fields
    }

    @Override
    public void onUpdated(MasterDataChangedMessage message) { … }
}
```

The dispatcher picks it up from the context — nothing to register, and the RabbitMQ consumer is not
touched. The three operation methods do nothing by default: reacting only to deletions, say, is a
legitimate choice and should not require writing two empty bodies to express it.

Two rules that implementation has to respect:

- **It runs inside the inbox transaction**, alongside the message record: everything commits or
  nothing does, and the message is applied exactly once however many times the broker delivers it.
  There is no need to check for repeats. Opening another transaction underneath — a `REQUIRES_NEW`,
  a second datasource, an outbound call — breaks that guarantee and leaves partial application to
  whoever wrote it.
- **`values()` is an open map** shaped by the publisher's own payload mapper. Translating it into
  this domain's types is the handler's job, and it is worth doing defensively: a field that exists
  today can disappear in the next `mto-configuration` deployment without this service hearing about
  it.

Two handlers claiming the same entity stop the application from starting: which one ran would
otherwise depend on classpath scanning order, which is a behaviour difference between two startups
of the same binary.

### Unknown entities are ignored, not failed

An event whose entity has no handler is logged and skipped. Treating it as an error would send most
of the normal traffic to the DLQ and turn every new entity type upstream into an outage here.

Such an event is still marked `PROCESSED` in the inbox, and that is correct: what to do with it was
already decided — nothing — and redelivering it would not change that. Nothing is lost either: the
inbox row keeps the original payload, so a handler written later can reprocess what was stored.

What *is* rejected straight to the DLQ is a message missing the minimum the contract promises — no
`data`, no `entityName`, or no `operation` — because without those the application layer cannot
decide anything, and rereading the same message will not add them.

### Ordering

The inbox stops the same message being applied twice; it does not stop an older message being
applied after a newer one. If an event fails and is rescheduled, the next event for the same
aggregate can overtake it, and the retry then writes the old state over the new one — an `UPDATED`
arriving behind a `DELETED` would even bring the project back.

`mto-configuration` numbers every message from a PostgreSQL sequence: global, monotonic, assigned by
the database, and published in the `sequenceNumber` header. Because it is monotonic for the whole
outbox it is also monotonic per aggregate, so keeping the last applied number per synchronized row
is enough. `project.source_sequence_number` (`V6`) is that watermark, and anything arriving below it
is discarded.

The check lives **inside the writing statement** — the `where` of the `on conflict do update`, and
the `where` of the deactivation — not in the handler. Between a read and a write fit two deliveries,
and the second would compare against a watermark that is already out of date. A discarded event
affects 0 rows, which is what the handler logs; it is not a failure and must not reach the DLQ.

Two details that are easy to get wrong:

- **An event with no sequence number is applied**, and keeps the stored watermark rather than
  clearing it. It cannot be known to be old, and rejecting it would leave the service consuming
  nothing if the publisher ever stopped sending the header. An unreadable value is treated the same
  as a missing one: what is lost is the ordering guard, not the event.
- **A deletion advances the watermark even when the project is already inactive.** Skipping the row
  would leave the watermark behind, and an `UPDATED` numbered below that deletion would reactivate
  the project — the very hole this closes.

Equal numbers are applied, not discarded: the same message redelivered is already caught by the
inbox, so a tie is never something older.

Ordering is per synchronized row. A second entity handler that needs the same guard adds its own
watermark column the same way.

### Integrity: the signature

Every message carries a `messageSignature` header computed over the bytes actually sent, and
`messageSignatureAlgorithm` saying how. The consumer recomputes it before doing anything with the
message; a mismatch is rejected straight to the DLQ, without retries and without reaching the inbox.
Recording as applied something whose origin is unknown would be the opposite of the point.

This is the only integrity check a consumer can redo. The `messageHash` *inside* the payload is
computed on the object before serializing, so verifying it would mean deserializing and
re-serializing — and that round trip does not preserve identity.

| `app.messaging.signature.secret` | Signature | What it protects against |
| --- | --- | --- |
| Shared with `mto-configuration` | HMAC-SHA256 | Tampering: whoever alters a message cannot recompute it |
| Empty (default) | Plain SHA-256 | Corruption only — anyone who changes the content can recompute the hash |

`app.messaging.signature.mode` decides how strict this is:

| Mode | A bad signature | A message that cannot be verified |
| --- | --- | --- |
| `DISABLED` | Accepted | Accepted |
| `OPTIONAL` (default) | **Rejected** | Accepted, with a warning logged once |
| `REQUIRED` | **Rejected** | **Rejected** |

"Cannot be verified" means either no signature at all, or one made with an algorithm this service
cannot compute — which happens when the two sides do not share the same secret: the publisher signs
with HMAC, this service can only manage SHA-256, and every comparison fails. That is a half-finished
configuration, not a forged message, and treating it as the latter would send **every valid
message** to the DLQ. Hence the default of `OPTIONAL`: a signature that does not match is always
rejected, but a message that cannot be checked does not take the consumer down.

Set `MESSAGING_SIGNATURE_SECRET` to the same value on both services and switch
`MESSAGING_SIGNATURE_MODE` to `REQUIRED` — that is how it should end up in production. Note that
`REQUIRED` also rejects messages published by hand from the management UI, since those carry no
signature; use `OPTIONAL` while testing that way.

The comparison is constant-time. Comparing signatures with `equals` leaks information: how long it
takes to return says how many leading characters the sender got right, and a valid signature can be
guessed byte by byte from that.

| Layer | Class | Role |
| --- | --- | --- |
| `configuration/rabbitmq` | `MasterDataRabbitProperties` | Typed names of the topology |
| `configuration/rabbitmq` | `RabbitMqConfiguration` | Exchange, queue, bindings, DLX/DLQ, converter, listener factory |
| `configuration/messaging` | `MessagePayloadSignatureVerifier`, `MessageSignatureProperties`, `MessageSignatureMode` | Recomputes the signature over the received bytes |
| `infrastructure/messaging/rabbitmq` | `MasterDataRabbitMqNames`, `MasterDataMessageHeaders` | The contract's names, split by owner |
| `infrastructure/messaging/rabbitmq` | `MasterDataEventConsumer` | Thin listener: logs metadata and delegates |
| `application/dto/messaging` | `MasterDataChangedMessage`, `MasterDataChangedEvent`, `MasterDataOperation` | The message contract |
| `application/service` | `MasterDataEventHandler` | Boundary between transport and application; one implementation |
| `application/service/impl` | `DispatchingMasterDataEventHandler` | Logs every change and routes it to the handler of its entity |
| `application/service` | `MasterDataEntityHandler` | **Extension point for the business logic**, one per entity |
| `application/dto/messaging` | `MasterDataEntityNames` | The nine entity names the publisher emits today |
| `application/dto/messaging` | `MasterDataEventContext` | Transport metadata beside the payload: the sequence number |
| `application/dto/messaging` | `InboxMessageCommand`, `InboxProcessingResult` | Transport-free input and outcome of the inbox |
| `application/service` | `InboxMessageService` | Runs a piece of work at most once per message |
| `application/service` | `MasterDataEventProcessor` | What the consumer talks to: inbox + handler |
| `application/service/impl` | `InboxMessageServiceImpl`, `IdempotentMasterDataEventProcessor` | Idempotency and failure recording |
| `infrastructure/messaging/rabbitmq` | `InboxMessageCommandFactory` | AMQP metadata → command, and the idempotency key |
| `application/service/impl` | `ExecutionPackageMasterDataHandler` | The only handler today: keeps `project` in step with its execution package |
| `infrastructure/persistence` | `InboxMessage`, `InboxMessageStatus`, `InboxMessageRepository` | The `inbox_message` table and its atomic operations |
| `infrastructure/persistence` | `ProjectRepository.upsertFromMasterData` / `deactivateFromMasterData` | The atomic project sync, `project.source_service` + `source_entity_id` (`V5`) |
| `application/dto/messaging` | `AsynchronousMessage`, `DomainEvent`, `MessageActor`, `MessageActorKind` | The envelope and payload of the own events (below) |
| `application/service` | `DomainEventPublisher` | The one door through which a service tells what it did |
| `application/service/impl` | `StockEvents`, `NoOpDomainEventPublisher` | The names and `values` of every own event; the publisher with the broker off |
| `infrastructure/messaging/rabbitmq` | `StockRabbitMqNames` | The own exchange, routing keys and event types |
| `infrastructure/messaging/outbox` | `OutboxService`, `OutboxRelayService`, `OutboxRabbitPublisher`, `MessageContextResolver`, `OutboxDomainEventPublisher`... | The outbox (a copy of `mto-configuration`'s `core/outbox`) |
| `configuration/outbox`, `configuration/rabbitmq` | `OutboxConfiguration`, `StockEventsProperties` | Every outbox piece as a `@Bean`, gone with `app.rabbitmq.enabled=false`; the exchange name |

## Published events

Everything this service tells the outside world goes through **one door**,
`DomainEventPublisher.publish(DomainEvent)` (`application/service`), called **inside the business
transaction** that makes the change. The implementation (`infrastructure/messaging/outbox`,
`OutboxDomainEventPublisher`) writes the event into `outbox_message` (`V10`) in that same
transaction, and a relay publishes it afterwards to RabbitMQ, waiting for the broker's confirm: the
event exists if and only if the change it tells was committed, and it survives a broker outage.
With `app.rabbitmq.enabled=false` the publisher is a `NoOpDomainEventPublisher` and nothing is
written (the tests, and an environment without a broker).

### Topology

| | Value |
|---|---|
| Exchange (own) | `mto.stock.exchange` (topic, durable; `app.rabbitmq.events.exchange`) |
| Routing key | `mto.stock.<entity>.<event>` (`StockRabbitMqNames`), e.g. `mto.stock.material.below-minimum` |
| Queue | **none here**: a queue belongs to whoever consumes it. `mto-notification` declares `mto.notification.stock.queue` bound to `mto.stock.#` |
| AMQP `message_id` | the id of the `outbox_message` row |
| Headers | `eventType`, `aggregateType` (the entity), `aggregateId`, `sequenceNumber` (global, increasing), `messageSignature`, `messageSignatureAlgorithm`, `traceparent`/`tracestate` |

The signature is computed over the bytes sent with `app.messaging.signature.secret` — **the same
value** as in `mto-configuration` and `mto-notification` (HMAC-SHA256 with a secret, plain SHA-256
without), by `MessagePayloadSignature`, the counterpart of the verifier used on the consuming side.

### Envelope

The same `AsynchronousMessage` as `mto-configuration`, so every source is read alike, with the two
keys the new producers add:

```json
{
  "operationId": "f0000000-0000-4000-8000-000000000002",
  "referenceId": "reservation-d0000000-0000-4000-8000-000000000001",
  "origin": "mto-stock",
  "creationDate": "2026-09-29T09:00:00Z",
  "eventType": "STOCK_RESERVATION_CANCELLED",
  "data": {
    "entityName": "reservation",
    "entityId": "d0000000-0000-4000-8000-000000000001",
    "eventName": "cancelled",
    "values": { "materialCode": "GA70", "warehouseCode": "ALM-HZL", "projectCode": "EP-6", "quantity": 4.000000, "status": "CANCELLED", "createdBy": "service-account-mto-maintenance-svc", "...": "..." }
  },
  "messageHash": "…",
  "actor": { "id": "6f1b1c8e-0000-4000-8000-000000000042", "username": "almacen.responsable", "kind": "PERSON" },
  "correlationId": "8c3b8c1a-1111-4222-8333-444444444444"
}
```

- `data` is a `DomainEvent` (`entityName`, `entityId`, `eventName`, `values`), not a
  `MasterDataChangedEvent`: `below-minimum` or `cancelled` are not a create, an update or a delete,
  and the event name travels as text so a consumer decides what to do with what it does not know.
- `eventType` is `STOCK_<ENTITY>_<EVENT>`; the consumer derives the activity type from the routing
  key (`stock.<entity>.<event>`).
- `messageHash` is SHA-256 over the JSON of the seven original keys only; `actor` and
  `correlationId` are outside it.
- `actor` is who asked for the operation, classified by this service because only it has the token
  in hand: `PERSON` (the `preferred_username` and `sub` of the token), `SERVICE` (a Keycloak service
  account, named `service-account-<client>`: `mto-maintenance` reserving and releasing material) or
  `SYSTEM` (nobody authenticated). Read in the thread that writes the outbox
  (`MessageContextResolver`), the only one that still has it.
- `correlationId` is the `X-Correlation-Id` header of the request in course (trimmed, printable
  ASCII, at most 200 characters; anything else counts as absent), else the id of the master-data
  message being processed (`MessagingAuditContext`), else `null` — the same value the Envers
  revision stores, so the activity registered by `mto-notification` joins the revision and the inbox
  row by one key.
- **Keys are only added.** Renaming or removing a key, an entity name, an event name or a routing
  key breaks `mto-notification`; a new key changes the example below in the same commit. `values`
  never carries anything that smells like a secret: `DomainEvent` rejects such keys (`password`,
  `secret`, `token`, `credential`, `otp`, `apiKey`...) at any depth before the event reaches the
  outbox. Null values do travel ("no external reference" is information).

### Events

One per hook; the values are built in one place, `StockEvents` (`application/service/impl`), and
every event has a real JSON example in `docs/messaging/examples/` that
`MessagingContractExamplesTest` builds with the real factory and compares with the file
(`MESSAGING_EXAMPLES_WRITE=true ./mvnw test -Dtest=MessagingContractExamplesTest` regenerates them).
`mto-notification` copies those files as its contract fixtures. The material, the warehouse and the
project travel with the same keys in every event (`materialId`, `materialCode`, `materialName`,
`unit`; `warehouseId`, `warehouseCode`, `warehouseName`; `projectId`, `projectCode`, `projectName`),
so a rule reads them alike.

| Event (`entity.event`) | When | `values` (besides the common ones) |
|---|---|---|
| `material.below-minimum` | the **total** available of the material (the sum over its warehouses, the same view as `GET /materials/{id}/stock` without a warehouse and as the `belowMinimum` filter) crosses below `minimumStockLevel`: it was at or above it before the operation and below after. Only at the crossing: a second output while already below does not publish again, and a material with no minimum (zero) never does. The operations that can cross are an output, a negative adjustment (`operation = OUTPUT`) and a reservation, new or updated with a larger quantity or another material (`RESERVATION`, with `quantity` what the available went down by); a transfer never changes the total, so it never publishes | material + `minimumStockLevel`, `availableBefore`, `availableAfter`, `quantity`, `operation`, `warehouseId` (where the operation happened) |
| `reservation.cancelled` | `DELETE /reservations/{id}` | material, warehouse, project + `quantity`, `status`, `reservedAt`, `releasedAt`, `createdBy` (who created it: `service-account-mto-maintenance-svc` for the ones `mto-maintenance` makes, so a rule can tell one touched by somebody else), `createdAt` |
| `reservation.released` | `POST /reservations/{id}/release` | the same as `cancelled` |
| `adjustment.registered` | `POST /movements/adjustments`, positive or negative | material, warehouse + `direction` (`POSITIVE`/`NEGATIVE`), `movementType`, `quantity`, `signedQuantity`, `occurredAt`, `externalReference`, `notes` (what the operator wrote) |

The `entityId` is the UUID of the material, the reservation or the adjustment's movement. The
aggregate of the outbox is the entity (`reservation`-`<id>`), so the relay's strict ordering per
aggregate keeps the events of one entity in the order they happened. A consumed reservation, an
entry, an output and a transfer publish nothing: `mto-maintenance` already tells what it consumes,
and the rest is the ledger doing its job.

### The crossing and the lock

The check lives in `InventoryBalanceServiceImpl`, the one place every write of the available goes
through. Each operation that reduces it locks the material row first
(`MaterialRepository.findByIdForUpdate`, `select ... for update`), updates the balance with the
conditional `UPDATE` as before, and only then sums the available of the material and compares it with
the minimum: with the lock, two concurrent outputs of the same material are serialized and exactly one
of them sees the crossing; without it both could read the sum at the same instant and publish twice,
or neither. The lock order is always material and then `inventory_balance`, also in a transfer
(`InventoryBalanceService.transfer`, one lock for the two rows), which is why a transfer is one
operation of the balance service and not an output followed by an entry. Updating a reservation is
one operation too (`InventoryBalanceService.moveReserved`), for both reasons. It locks the material
before touching any balance — the old and the new one, in id order, when the material changes —
where a release followed by a new reservation took the balance row first and the material second, the
opposite order of an output, and PostgreSQL aborted one of the two as a deadlock. And the check
compares the total before and after the whole update, not after its second half: what lowers the
available is the difference when the material stays (nothing when only the warehouse changes or the
quantity does not rise) and the whole quantity for a new material, each material with its own before
and after. Released and reserved again, an update that lowered the quantity of a material already
below its minimum "crossed" it from the intermediate state and published.

### The outbox

A copy of `core/outbox` of `mto-configuration` (the same one `mto-maintenance` carries), wired as
`@Bean`s in `configuration/outbox` (all gone with `app.rabbitmq.enabled=false`):

- `OutboxService.save` writes the row in the business transaction and, on commit, wakes the relay
  (`immediate-dispatch`); the scheduled poll (`publisher-fixed-delay`, 5 s) is the safety net.
- `OutboxRabbitPublisher` sends with `mandatory=true` and **waits for the publisher confirm**
  (`spring.rabbitmq.publisher-confirm-type=correlated`, `publisher-returns=true`): a nack, an
  unroutable return or a timeout is a failure, and without confirms the relay refuses to start.
- Failures retry with exponential backoff and jitter (`max-attempts` 20 covers more than an hour of
  broker outage), then the row is `FAILED` and stays for someone to look at; `POST /actuator/outbox`
  (`ops-write`) redrives them, `GET /actuator/outbox` (`ops-metrics`) shows the counts.
  `app.outbox.enabled=false` stops the relay only (the outbox keeps writing).
- **The relay publishes only what is still its own.** A batch is claimed at once (`IN_PROGRESS`,
  invisible for `claim-visibility-timeout`, 5 m), but each message the broker does not confirm costs
  `confirm-timeout` (10 s): a batch of 50 could outlast its visibility, and another replica, or the
  next pass, claimed and published the tail while the first relay was still on it — duplicates and,
  within an aggregate, disorder. The claim token is the `next_attempt_at` of the `IN_PROGRESS` row
  (every claim writes a strictly later instant, truncated to microseconds, the precision of the
  column); before each publish the relay renews it with a conditional `UPDATE` (`renewClaim`, the
  row count is the answer) and does not publish with 0 rows (`outbox.claim.lost.total`).
  Rescheduling, failing and releasing carry the same condition; `markPublished` does not, on
  purpose: a confirmed message is published whoever holds the claim.
- **The attempt is counted when the message is claimed**, not when its failure is recorded, so a
  message that kills the process, or whose failure can never be written, also runs out: a row that
  reaches a claim with its attempts spent goes `FAILED` in that transaction and is not handed out.
  Until then it holds its aggregate; once `FAILED` the next ones leave, as before.
- **A pass drains.** With the order per aggregate a batch carries one message per aggregate, so N
  events of one entity used to leave one per `publisher-fixed-delay`. A pass now claims batches
  until there is no work, until `pass-time-budget` (30 s) is spent or until a whole batch publishes
  nothing (the broker is not there); at the deadline what was claimed and not started is released
  (`PENDING`, due now, without the attempt it did not make). A pass lasts at most
  `pass-time-budget + confirm-timeout`.
- **Timeouts that contradict each other stop the startup** (`OutboxProperties.validate()`), naming
  the property: `max-attempts` and `batch-size` at least 1, the three durations positive,
  `claim-visibility-timeout >= 2 × confirm-timeout` and `pass-time-budget + confirm-timeout <=
  claim-visibility-timeout`. The defaults pass; an override that breaks them no longer starts.
- Not covered, by design: a single publish that takes longer than the whole visibility after
  renewing can still be duplicated (delivery is at-least-once; consumers discard by
  `sequenceNumber`), and a claim is judged expired with each replica's clock — a skewed clock turns
  into a skipped publish, not a duplicate. No migration came with this: no column or index is new.
- Metrics `outbox.messages.pending`, `outbox.messages.in.progress`, `outbox.messages.failed`,
  `outbox.pending.oldest.age.seconds` (the useful alarm: if it ages, the relay is broken),
  `outbox.publish.total{result=success|failure}` and `outbox.claim.lost.total` (a message this relay
  did not publish because its claim was no longer its own: passes or publishes slower than the
  visibility).
- Published rows are purged after `app.outbox.purge.retention` (7 days), in batches.
- The trace context of the operation is stored in the row and restored when publishing, so the
  publication span hangs from the request that caused it and not from the scheduler.

The tests of the relay (`OutboxRelayDataJpaTest`, against a real PostgreSQL), the wiring
(`OutboxWiringTest`) and the pieces (`OutboxRabbitPublisherTest`...) are the ones of
`mto-configuration`, on the same copy.

| Variable | Default | What it does |
| --- | --- | --- |
| `APP_RABBITMQ_EVENTS_EXCHANGE` | `mto.stock.exchange` | The own exchange |
| `APP_OUTBOX_ENABLED` | `true` | `false` keeps writing the events and stops publishing them |
| `APP_OUTBOX_MAX_ATTEMPTS`, `APP_OUTBOX_INITIAL_RETRY_DELAY`, `APP_OUTBOX_MAX_RETRY_DELAY` | `20`, `5s`, `5m` | The retries of the relay |
| `APP_OUTBOX_PUBLISHER_FIXED_DELAY` | `5s` | The safety-net poll |
| `app.outbox.claim-visibility-timeout`, `app.outbox.confirm-timeout`, `app.outbox.pass-time-budget` | `5m`, `10s`, `30s` | The claim, the wait for the confirm and how long a pass keeps draining (no environment variable: `APP_OUTBOX_PASS_TIME_BUDGET`... through relaxed binding); checked against each other at startup |
| `APP_OUTBOX_IMMEDIATE_DISPATCH` | `true` | Publish as soon as the transaction commits |
| `APP_OUTBOX_PURGE_ENABLED`, `APP_OUTBOX_PURGE_RETENTION` | `true`, `7d` | The purge of the published rows |
