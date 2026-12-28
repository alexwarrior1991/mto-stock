package com.alejandro.mtostock.application.service.impl;

import com.alejandro.mtostock.application.dto.origin.OriginRequest;
import com.alejandro.mtostock.application.dto.origin.OriginResponse;
import com.alejandro.mtostock.application.dto.origin.OriginTypeDto;
import com.alejandro.mtostock.application.mapper.OriginMapperImpl;
import com.alejandro.mtostock.infrastructure.persistence.entity.Origin;
import com.alejandro.mtostock.infrastructure.persistence.entity.OriginType;
import com.alejandro.mtostock.application.dto.assembly.AssemblyComponentRequest;
import com.alejandro.mtostock.application.dto.assembly.AssemblyRequest;
import com.alejandro.mtostock.application.dto.assembly.AssemblyResponse;
import com.alejandro.mtostock.application.dto.assembly.AssemblyUpdateRequest;
import com.alejandro.mtostock.application.dto.messaging.InboxMessageCommand;
import com.alejandro.mtostock.application.dto.messaging.MasterDataChangedEvent;
import com.alejandro.mtostock.application.dto.messaging.MasterDataChangedMessage;
import com.alejandro.mtostock.application.dto.messaging.MasterDataEntityNames;
import com.alejandro.mtostock.application.dto.messaging.MasterDataEventContext;
import com.alejandro.mtostock.application.dto.messaging.MasterDataOperation;
import com.alejandro.mtostock.application.dto.messaging.InboxProcessingResult;
import com.alejandro.mtostock.application.dto.reservation.ReservationUpdateRequest;
import com.alejandro.mtostock.application.dto.reservation.ReservationRequest;
import com.alejandro.mtostock.application.dto.reservation.ReservationResponse;
import com.alejandro.mtostock.application.dto.reservation.ReservationStatusDto;
import com.alejandro.mtostock.application.dto.stock.StockMovementEntryRequest;
import com.alejandro.mtostock.application.dto.stock.StockMovementOutputRequest;
import com.alejandro.mtostock.application.dto.stock.StockMovementResponse;
import com.alejandro.mtostock.application.exception.IdempotencyKeyConflictException;
import com.alejandro.mtostock.application.exception.ReservationException;
import com.alejandro.mtostock.application.mapper.AssemblyMapperImpl;
import com.alejandro.mtostock.application.mapper.AuditableMapper;
import com.alejandro.mtostock.application.mapper.AuditableMapperImpl;
import com.alejandro.mtostock.application.mapper.MaterialMapperImpl;
import com.alejandro.mtostock.application.mapper.ProjectMapperImpl;
import com.alejandro.mtostock.application.mapper.ReservationMapper;
import com.alejandro.mtostock.application.mapper.ReservationMapperImpl;
import com.alejandro.mtostock.application.mapper.ReservationStatusMapperImpl;
import com.alejandro.mtostock.application.mapper.StockMovementMapper;
import com.alejandro.mtostock.application.mapper.StockMovementMapperImpl;
import com.alejandro.mtostock.application.mapper.StockMovementTypeMapperImpl;
import com.alejandro.mtostock.application.mapper.SupplierMapperImpl;
import com.alejandro.mtostock.application.mapper.WarehouseMapperImpl;
import com.alejandro.mtostock.application.service.BOMCalculationService;
import com.alejandro.mtostock.application.service.EntityAuditService;
import com.alejandro.mtostock.application.service.InboxMessageService;
import com.alejandro.mtostock.application.service.MasterDataEventHandler;
import com.alejandro.mtostock.configuration.JpaAuditingConfiguration;
import com.alejandro.mtostock.configuration.cache.CacheInvalidator;
import com.alejandro.mtostock.infrastructure.persistence.entity.EntityReferenceFactory;
import com.alejandro.mtostock.infrastructure.persistence.entity.InboxMessage;
import com.alejandro.mtostock.infrastructure.persistence.entity.Project;
import com.alejandro.mtostock.infrastructure.persistence.entity.InboxMessageStatus;
import com.alejandro.mtostock.infrastructure.persistence.entity.Material;
import com.alejandro.mtostock.infrastructure.persistence.entity.StockMovement;
import com.alejandro.mtostock.infrastructure.persistence.entity.StockMovementType;
import com.alejandro.mtostock.infrastructure.persistence.entity.Warehouse;
import com.alejandro.mtostock.infrastructure.persistence.repository.AssemblyRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.IdempotentRequestRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.InboxMessageRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.InventoryBalanceRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.MaterialRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.ProjectRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.ReservationRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.StockMovementRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.SupplierRepository;
import com.alejandro.mtostock.infrastructure.persistence.repository.WarehouseRepository;
import com.alejandro.mtostock.infrastructure.persistence.specification.ReservationSpecification;
import com.alejandro.mtostock.infrastructure.persistence.specification.StockMovementSpecification;
import com.alejandro.mtostock.support.PostgreSQLTestContainer;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * La idempotencia de punta a punta contra PostgreSQL, en sus dos formas: el inbox, que aplica una
 * sola vez cada evento de datos maestros, y las escrituras con {@code Idempotency-Key}, que dejan
 * una sola reserva o una sola salida por clave.
 *
 * <p>Está aquí, en el paquete del servicio, y no entre los tests de repositorio, porque lo que se
 * prueba es el servicio completo sobre SQL real. Con un doble de repositorio no probaría nada: la
 * idempotencia no la decide el código, la decide la restricción única de la tabla, y un doble
 * devuelve lo que se le diga. Los servicios se montan a mano, con los repositorios de verdad y, para
 * las escrituras, los mappers generados; {@link JpaAuditingConfiguration} rellena las columnas de
 * auditoría de lo que guardan.</p>
 *
 * <p>Lo que no cabe aquí es la carrera entre dos peticiones <b>simultáneas</b>: haría falta mantener
 * dos transacciones abiertas a la vez sobre dos conexiones, y un test transaccional tiene una. Esa
 * espera la aporta PostgreSQL —bloqueando a la segunda en el índice único mientras la primera no ha
 * confirmado, o en la fila si ya estaba confirmada—; lo que se comprueba aquí es lo que ve la segunda
 * cuando la primera ya terminó, que es el resultado de esa espera. La espera misma, con dos
 * transacciones de verdad, está para las claves de las escrituras en
 * {@code InventoryRepositoryDataJpaTest}.</p>
 *
 * <p>Por la misma razón están aquí otras dos cosas que solo decide el SQL de verdad: que consumir una
 * reserva deja el libro y el saldo cuadrando, y que modificar un conjunto sustituye su lista de
 * materiales sin chocar con la restricción única de sus líneas.</p>
 *
 * <p>La excepción a lo de las peticiones simultáneas es la carrera entre dos transiciones de una misma
 * reserva: ahí lo que se prueba es el bloqueo de su fila, que solo existe entre dos transacciones de
 * verdad, así que ese caso sale de la transacción del test y abre las suyas. Lo mismo la modificación
 * de una reserva frente a una salida del mismo material: lo que se prueba es el orden de sus bloqueos.</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import(JpaAuditingConfiguration.class)
class InboxIdempotencyDataJpaTest extends PostgreSQLTestContainer {

    private static final String MESSAGE_ID = "0f8b1f4c-3f6a-4a6d-9a2a-1c9f5f6f2b10";
    private static final String SOURCE_SERVICE = "mto-configuration";
    private static final String CALLER = "mto-maintenance-svc";
    private static final String PAYLOAD = """
            {"operationId":"0f8b1f4c-3f6a-4a6d-9a2a-1c9f5f6f2b10","eventType":"MASTER_DATA_STATION_UPDATED"}""";

    @DynamicPropertySource
    static void postgreSQLProperties(DynamicPropertyRegistry registry) {
        registerPostgreSQLProperties(registry);
    }

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private InboxMessageRepository inboxMessageRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private MaterialRepository materialRepository;

    @Autowired
    private WarehouseRepository warehouseRepository;

    @Autowired
    private SupplierRepository supplierRepository;

    @Autowired
    private AssemblyRepository assemblyRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private StockMovementRepository stockMovementRepository;

    @Autowired
    private InventoryBalanceRepository inventoryBalanceRepository;

    @Autowired
    private IdempotentRequestRepository idempotentRequestRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void theWorkRunsOnceAcrossTwoDeliveriesOfTheSameMessage() {
        InboxMessageService service = new InboxMessageServiceImpl(inboxMessageRepository);
        AtomicInteger executions = new AtomicInteger();

        InboxProcessingResult first = service.process(command(), executions::incrementAndGet);
        entityManager.clear();
        InboxProcessingResult second = service.process(command(), executions::incrementAndGet);

        assertEquals(InboxProcessingResult.PROCESSED, first);
        assertEquals(InboxProcessingResult.DUPLICATE_SKIPPED, second);
        assertEquals(1, executions.get());

        InboxMessage stored = reload();
        assertEquals(InboxMessageStatus.PROCESSED, stored.getStatus());
        // El duplicado no gasta intento: no llega a reclamar nada.
        assertEquals(1, stored.getProcessingAttempts());
        assertEquals(1, inboxMessageRepository.count());
    }

    /**
     * Ciclo completo de fallo y reintento. El estado fallido lo escribe {@code recordFailure} en su
     * propia transacción porque la del intento revierte y se lo llevaría por delante.
     */
    @Test
    void aFailedMessageIsRecordedAndCanBeRetriedUntilItSucceeds() {
        InboxMessageService service = new InboxMessageServiceImpl(inboxMessageRepository);
        RuntimeException failure = new IllegalStateException("database is down");

        assertThrows(IllegalStateException.class, () -> service.process(command(), () -> {
            throw failure;
        }));
        service.recordFailure(command(), failure);
        entityManager.clear();

        InboxMessage afterFailure = reload();
        assertEquals(InboxMessageStatus.FAILED, afterFailure.getStatus());
        assertTrue(afterFailure.getFailureReason().contains("database is down"));

        AtomicInteger executions = new AtomicInteger();
        InboxProcessingResult retry = service.process(command(), executions::incrementAndGet);
        entityManager.clear();

        assertEquals(InboxProcessingResult.PROCESSED, retry);
        assertEquals(1, executions.get());
        assertEquals(InboxMessageStatus.PROCESSED, reload().getStatus());
    }

    /**
     * La cadena entera sobre la base de datos real: inbox, despachador y manejador de paquetes de
     * ejecucion. Dos entregas del mismo evento dejan un solo proyecto, que es el resultado que le
     * importa a alguien, no el numero de veces que se llamo a un metodo.
     */
    @Test
    void twoDeliveriesOfAnExecutionPackageLeaveASingleSynchronizedProject() {
        InboxMessageService inbox = new InboxMessageServiceImpl(inboxMessageRepository);
        MasterDataEventHandler dispatcher = new DispatchingMasterDataEventHandler(
                List.of(new ExecutionPackageMasterDataHandler(projectRepository, mock(CacheInvalidator.class))));
        MasterDataChangedMessage message = executionPackageCreated();

        inbox.process(command(), () -> dispatcher.handle(message, new MasterDataEventContext(10L)));
        entityManager.flush();
        entityManager.clear();
        inbox.process(command(), () -> dispatcher.handle(message, new MasterDataEventContext(10L)));
        entityManager.flush();
        entityManager.clear();

        Project project = projectRepository
                .findBySourceServiceAndSourceEntityId("mto-configuration", "42")
                .orElseThrow();
        assertEquals("EP-42", project.getCode());
        assertEquals("Tramo Sants-Sagrera", project.getName());
        assertTrue(project.getActive());
        assertEquals(1, projectRepository.count());
    }

    /** Una entidad sin manejador no rompe nada y no deja rastro en las tablas de negocio. */
    @Test
    void aCantileverChangeIsRecordedInTheInboxAndTouchesNoProject() {
        InboxMessageService inbox = new InboxMessageServiceImpl(inboxMessageRepository);
        MasterDataEventHandler dispatcher = new DispatchingMasterDataEventHandler(
                List.of(new ExecutionPackageMasterDataHandler(projectRepository, mock(CacheInvalidator.class))));
        MasterDataChangedMessage cantilever = new MasterDataChangedMessage(
                UUID.fromString(MESSAGE_ID), "cantilever-7", "mto-configuration", Instant.now(),
                "MASTER_DATA_CANTILEVER_UPDATED",
                new MasterDataChangedEvent(MasterDataEntityNames.CANTILEVER, "7",
                        MasterDataOperation.UPDATED, Map.of("stagger", "0.20")),
                "hash");

        InboxProcessingResult result = inbox.process(command(), () -> dispatcher.handle(cantilever, new MasterDataEventContext(10L)));
        entityManager.flush();
        entityManager.clear();

        assertEquals(InboxProcessingResult.PROCESSED, result);
        assertEquals(0, projectRepository.count());
        assertEquals(InboxMessageStatus.PROCESSED, reload().getStatus());
    }

    /**
     * La reserva de punta a punta: servicio, motor, saldo y tabla de claves sobre PostgreSQL. La
     * primera reserva se lleva todo el disponible, así que un reintento que volviera a validar
     * existencias respondería 409 aunque la reserva ya estuviera hecha: con la clave no valida nada,
     * no reserva otra vez y devuelve la misma reserva.
     */
    @Test
    void aReservationRepeatedWithTheSameKeyIsMadeOnceEvenWithNothingLeftToReserve() {
        Stock stock = stock("4.000000");
        ReservationServiceImpl reservations = reservationService();
        ReservationRequest request = new ReservationRequest(stock.material().getId(), stock.warehouse().getId(),
                stock.project().getId(), new BigDecimal("4.000000"), null);

        ReservationResponse first = reservations.create(request, "mto-maintenance:line-1:reserve");
        entityManager.flush();
        entityManager.clear();
        ReservationResponse retry = reservations.create(request, "mto-maintenance:line-1:reserve");

        assertEquals(first.id(), retry.id());
        assertEquals(reservations.findById(first.id()), retry);
        assertEquals(1, reservationRepository.findAll(ReservationSpecification.materialIdEquals(stock.material().getId())).size());
        assertEquals(0, new BigDecimal("4").compareTo(inventoryBalanceRepository.calculateReservedQuantity(
                stock.material().getId(), stock.warehouse().getId(), BigDecimal.ZERO)));
    }

    /** Lo mismo con la salida, que es la que descuenta el físico: dos peticiones, un apunte y un descuento. */
    @Test
    void anOutputRepeatedWithTheSameKeyTakesTheMaterialOutOnce() {
        Stock stock = stock("3.000000");
        StockMovementServiceImpl movements = stockMovementService();
        StockMovementOutputRequest request = new StockMovementOutputRequest(stock.material().getId(), stock.warehouse().getId(),
                stock.project().getId(), null, new BigDecimal("3.000000"), null, "MO-000001", "Maintenance order MO-000001");

        StockMovementResponse first = movements.registerOutput(request, "mto-maintenance:line-1:output");
        entityManager.flush();
        entityManager.clear();
        StockMovementResponse retry = movements.registerOutput(request, "mto-maintenance:line-1:output");

        assertEquals(first.id(), retry.id());
        assertEquals(movements.findById(first.id()), retry);
        assertEquals(1, stockMovementRepository.findAll(StockMovementSpecification.materialIdEquals(stock.material().getId())
                .and(StockMovementSpecification.typeEquals(StockMovementType.OUTPUT))).size());
        assertEquals(0, BigDecimal.ZERO.compareTo(inventoryBalanceRepository.calculatePhysicalQuantity(
                stock.material().getId(), stock.warehouse().getId(), BigDecimal.ZERO)));
    }

    /** La misma clave con otro cuerpo no escribe nada: ni otra reserva ni otro descuento del disponible. */
    @Test
    void aKeyReusedWithAnotherBodyIsRejectedAndWritesNothing() {
        Stock stock = stock("10.000000");
        ReservationServiceImpl reservations = reservationService();
        UUID materialId = stock.material().getId();
        UUID warehouseId = stock.warehouse().getId();
        reservations.create(new ReservationRequest(materialId, warehouseId, stock.project().getId(), new BigDecimal("4.000000"), null), "key-1");
        entityManager.flush();
        entityManager.clear();

        ReservationRequest other = new ReservationRequest(materialId, warehouseId, stock.project().getId(), new BigDecimal("5.000000"), null);
        assertThrows(IdempotencyKeyConflictException.class, () -> reservations.create(other, "key-1"));

        assertEquals(1, reservationRepository.findAll(ReservationSpecification.materialIdEquals(materialId)).size());
        assertEquals(0, new BigDecimal("4").compareTo(inventoryBalanceRepository.calculateReservedQuantity(materialId, warehouseId, BigDecimal.ZERO)));
    }

    /**
     * La fecha no cuenta: un reintento que trae la hora de su intento es la misma reserva, y la que
     * queda es la del primero. Sin esto el cliente tenía que dejar la fecha fuera para poder reintentar.
     */
    @Test
    void aRetryWithAnotherDateIsTheSameReservationAndKeepsTheFirstDate() {
        Stock stock = stock("4.000000");
        ReservationServiceImpl reservations = reservationService();
        Instant firstAttempt = Instant.parse("2026-09-01T08:00:00Z");

        ReservationResponse first = reservations.create(new ReservationRequest(stock.material().getId(), stock.warehouse().getId(),
                stock.project().getId(), new BigDecimal("4.000000"), firstAttempt), "mto-maintenance:line-1:reserve");
        entityManager.flush();
        entityManager.clear();
        ReservationResponse retry = reservations.create(new ReservationRequest(stock.material().getId(), stock.warehouse().getId(),
                stock.project().getId(), new BigDecimal("4.000000"), firstAttempt.plusSeconds(90)), "mto-maintenance:line-1:reserve");

        assertEquals(first.id(), retry.id());
        assertEquals(firstAttempt, retry.reservedAt());
        assertEquals(1, reservationRepository.findAll(ReservationSpecification.materialIdEquals(stock.material().getId())).size());
    }

    /**
     * La purga olvida las claves usadas antes del corte, y solo esas. Lo que crearon sigue donde
     * estaba; lo único que se pierde es reconocer el reintento, que pasa a ser una petición nueva: es
     * el contrato, y por eso el plazo tiene que sobrar frente a lo que tarda un cliente en reintentar.
     */
    @Test
    void thePurgeForgetsTheExpiredKeysAndARetryWithOneIsANewRequest() {
        Stock stock = stock("12.000000");
        ReservationServiceImpl reservations = reservationService();
        ReservationRequest request = new ReservationRequest(stock.material().getId(), stock.warehouse().getId(),
                stock.project().getId(), new BigDecimal("4.000000"), null);
        ReservationResponse expired = reservations.create(request, "expired-key");
        ReservationResponse recent = reservations.create(request, "recent-key");
        entityManager.flush();
        // PostgreSQL pone la misma hora a todo lo escrito en una transacción: la clave vieja se envejece a mano.
        entityManager.createNativeQuery("update idempotent_request set created_at = now() - interval '31 days' "
                + "where idempotency_key = 'expired-key'").executeUpdate();
        entityManager.clear();

        assertEquals(1, idempotentRequestService().purgeClaimedBefore(Instant.now().minus(Duration.ofDays(30))));

        assertEquals(recent.id(), reservations.create(request, "recent-key").id());
        ReservationResponse afterExpiry = reservations.create(request, "expired-key");
        assertNotEquals(expired.id(), afterExpiry.id());
        assertTrue(reservationRepository.findById(expired.id()).isPresent());
        assertEquals(3, reservationRepository.findAll(ReservationSpecification.materialIdEquals(stock.material().getId())).size());
    }

    /**
     * Consumir una reserva deja su salida en el libro, y el libro y el saldo cuadran: entran 10, se
     * reservan 4 y se consumen, y el libro suma 6, que es el físico. Antes el físico bajaba a 6 y el
     * libro seguía sumando 10.
     */
    @Test
    void consumingAReservationLeavesTheLedgerAndTheBalanceAgreeing() {
        Stock stock = ledgerStock("10.000000");
        ReservationServiceImpl reservations = reservationService();
        ReservationResponse reservation = reservations.create(new ReservationRequest(stock.material().getId(),
                stock.warehouse().getId(), stock.project().getId(), new BigDecimal("4.000000"), null), null);
        entityManager.flush();
        entityManager.clear();

        ReservationResponse consumed = reservations.consume(reservation.id());
        entityManager.flush();
        entityManager.clear();

        assertEquals(ReservationStatusDto.CONSUMED, consumed.status());
        List<StockMovement> outputs = outputsOf(stock);
        assertEquals(1, outputs.size());
        StockMovement output = outputs.getFirst();
        assertEquals(reservation.id(), output.getReservation().getId());
        assertEquals(stock.project().getId(), output.getProject().getId());
        assertEquals(0, new BigDecimal("4").compareTo(output.getQuantity()));
        assertEquals(0, new BigDecimal("6").compareTo(ledgerTotal(stock)));
        assertEquals(0, new BigDecimal("6").compareTo(inventoryBalanceRepository.calculatePhysicalQuantity(
                stock.material().getId(), stock.warehouse().getId(), BigDecimal.ZERO)));
        assertEquals(0, BigDecimal.ZERO.compareTo(inventoryBalanceRepository.calculateReservedQuantity(
                stock.material().getId(), stock.warehouse().getId(), BigDecimal.ZERO)));
    }

    /**
     * El origen no cuenta en la huella: una petición que se quedó en duda antes de que quien llama
     * supiera mandarlo se repite, ya desplegado, con la misma clave y con el origen, y recibe lo que
     * creó la primera, no un 409 {@code IDEM-001}. Vale para la reserva y para la salida, y lo creado
     * sigue como se creó, sin origen: no se inventa después.
     */
    @Test
    void aRetryThatNowCarriesTheOriginIsTheSameRequestAndNotAConflict() {
        Stock stock = stock("10.000000");
        ReservationServiceImpl reservations = reservationService();
        StockMovementServiceImpl movements = stockMovementService();
        UUID materialId = stock.material().getId();
        UUID warehouseId = stock.warehouse().getId();
        UUID projectId = stock.project().getId();
        OriginRequest origin = new OriginRequest(OriginTypeDto.MAINTENANCE_ORDER, UUID.randomUUID(), "MO-000001");

        ReservationResponse reserved = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("4.000000"), null), "line-1:reserve");
        StockMovementResponse output = movements.registerOutput(new StockMovementOutputRequest(materialId, warehouseId, projectId, null,
                new BigDecimal("3.000000"), null, "MO-000001", "Maintenance order MO-000001"), "line-2:output");
        entityManager.flush();
        entityManager.clear();
        ReservationResponse reservedAgain = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("4.000000"), null, origin), "line-1:reserve");
        StockMovementResponse outputAgain = movements.registerOutput(new StockMovementOutputRequest(materialId, warehouseId, projectId, null,
                new BigDecimal("3.000000"), null, "MO-000001", "Maintenance order MO-000001", origin), "line-2:output");

        assertEquals(reserved.id(), reservedAgain.id());
        assertNull(reservedAgain.origin());
        assertEquals(output.id(), outputAgain.id());
        assertNull(outputAgain.origin());
        assertEquals(1, reservationRepository.findAll(ReservationSpecification.materialIdEquals(materialId)).size());
        assertEquals(1, outputsOf(stock).size());
        assertEquals(0, new BigDecimal("7").compareTo(inventoryBalanceRepository.calculatePhysicalQuantity(materialId, warehouseId, BigDecimal.ZERO)));
        assertEquals(0, new BigDecimal("4").compareTo(inventoryBalanceRepository.calculateReservedQuantity(materialId, warehouseId, BigDecimal.ZERO)));

        // Y al revés: con origen la primera vez, el reintento sin él devuelve lo creado, con su origen.
        ReservationResponse withOrigin = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("1.000000"), null, origin), "line-3:reserve");
        entityManager.flush();
        entityManager.clear();
        ReservationResponse withOriginAgain = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("1.000000"), null), "line-3:reserve");
        assertEquals(withOrigin.id(), withOriginAgain.id());
        assertEquals(new OriginResponse(OriginTypeDto.MAINTENANCE_ORDER, origin.id(), "MO-000001"), withOriginAgain.origin());

        // Lo demás sigue contando: otra cantidad con la misma clave es otra petición.
        assertThrows(IdempotencyKeyConflictException.class, () -> reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("5.000000"), null, origin), "line-1:reserve"));
    }

    /**
     * Una reserva con origen, consumida por sus dos caminos: {@code /consume} y una salida con
     * {@code reservationId}. La salida que queda en el libro lleva el origen de la reserva en los dos,
     * aunque la petición de salida traiga otro; y se encuentra por su código, como la reserva.
     */
    @Test
    void theOutputThatConsumesAReservationInheritsItsOriginOnBothPaths() {
        Stock stock = ledgerStock("10.000000");
        ReservationServiceImpl reservations = reservationService();
        StockMovementServiceImpl movements = stockMovementService();
        UUID materialId = stock.material().getId();
        UUID warehouseId = stock.warehouse().getId();
        UUID projectId = stock.project().getId();
        UUID orderId = UUID.randomUUID();
        OriginRequest order = new OriginRequest(OriginTypeDto.MAINTENANCE_ORDER, orderId, "MO-000042");
        OriginResponse expected = new OriginResponse(OriginTypeDto.MAINTENANCE_ORDER, orderId, "MO-000042");
        ReservationResponse consumedDirectly = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("4.000000"), null, order), null);
        ReservationResponse consumedByAnOutput = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("2.000000"), null, order), null);
        assertEquals(expected, consumedDirectly.origin());
        entityManager.flush();
        entityManager.clear();

        ReservationResponse consumed = reservations.consume(consumedDirectly.id());
        StockMovementResponse output = movements.registerOutput(new StockMovementOutputRequest(materialId, warehouseId, projectId,
                consumedByAnOutput.id(), new BigDecimal("2.000000"), null, "MO-000042", null,
                new OriginRequest(OriginTypeDto.PRODUCTION_REPORT, UUID.randomUUID(), "PR-000009")), null);
        entityManager.flush();
        entityManager.clear();

        assertEquals(ReservationStatusDto.CONSUMED, consumed.status());
        assertEquals(expected, consumed.origin());
        assertEquals(expected, output.origin());
        List<StockMovement> outputs = outputsOf(stock);
        assertEquals(2, outputs.size());
        for (StockMovement written : outputs) {
            assertEquals(new Origin(OriginType.MAINTENANCE_ORDER, orderId, "MO-000042"), written.getOrigin());
        }
        assertEquals(Set.of(consumedDirectly.id(), consumedByAnOutput.id()),
                outputs.stream().map(written -> written.getReservation().getId()).collect(Collectors.toSet()));
        assertEquals(2, movements.search(null, null, null, materialId, null, null, null, " MO-000042 ", PageRequest.of(0, 20)).content().size());
        assertEquals(0, movements.search(null, null, null, materialId, null, null, null, "PR-000009", PageRequest.of(0, 20)).content().size());
        assertEquals(2, reservations.search(null, null, null, materialId, "MO-000042", PageRequest.of(0, 20)).content().size());
        // La entrada con la que empezó el almacén no viene de ninguna orden.
        assertEquals(3, movements.search(null, null, null, materialId, null, null, null, null, PageRequest.of(0, 20)).content().size());
        assertEquals(0, new BigDecimal("4").compareTo(ledgerTotal(stock)));
    }

    /**
     * Sin origen en la reserva vale el de la petición de salida, y una salida directa guarda el suyo.
     * Una reserva sin origen consumida con {@code /consume} deja una salida sin él: no se inventa.
     * Y modificar una reserva ({@code PUT}) no toca su origen.
     */
    @Test
    void theOriginOfTheRequestStandsOnlyWhenTheReservationHasNoneAndAnUpdateKeepsIt() {
        Stock stock = ledgerStock("10.000000");
        ReservationServiceImpl reservations = reservationService();
        StockMovementServiceImpl movements = stockMovementService();
        UUID materialId = stock.material().getId();
        UUID warehouseId = stock.warehouse().getId();
        UUID projectId = stock.project().getId();
        UUID reportId = UUID.randomUUID();
        OriginRequest report = new OriginRequest(OriginTypeDto.PRODUCTION_REPORT, reportId, "PR-000007");
        OriginResponse expected = new OriginResponse(OriginTypeDto.PRODUCTION_REPORT, reportId, "PR-000007");
        ReservationResponse plain = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("1.000000"), null), null);
        ReservationResponse plainToo = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("1.000000"), null), null);
        ReservationResponse ofTheReport = reservations.create(
                new ReservationRequest(materialId, warehouseId, projectId, new BigDecimal("2.000000"), null, report), null);
        entityManager.flush();
        entityManager.clear();

        StockMovementResponse withTheRequestsOrigin = movements.registerOutput(new StockMovementOutputRequest(materialId, warehouseId,
                projectId, plain.id(), new BigDecimal("1.000000"), null, null, null, report), null);
        StockMovementResponse direct = movements.registerOutput(new StockMovementOutputRequest(materialId, warehouseId,
                projectId, null, new BigDecimal("3.000000"), null, "PR-000007", null, report), null);
        StockMovementResponse directWithout = movements.registerOutput(new StockMovementOutputRequest(materialId, warehouseId,
                projectId, null, new BigDecimal("1.000000"), null, "PR-000008", null), null);
        reservations.consume(plainToo.id());
        ReservationResponse updated = reservations.update(ofTheReport.id(),
                new ReservationUpdateRequest(warehouseId, projectId, new BigDecimal("3.000000")));
        entityManager.flush();
        entityManager.clear();

        assertNull(plain.origin());
        assertEquals(expected, withTheRequestsOrigin.origin());
        assertEquals(expected, direct.origin());
        assertNull(directWithout.origin());
        assertEquals("PR-000008", directWithout.externalReference());
        StockMovement ofThePlainReservation = outputsOf(stock).stream()
                .filter(written -> written.getReservation() != null && written.getReservation().getId().equals(plainToo.id()))
                .findFirst().orElseThrow();
        assertNull(ofThePlainReservation.getOrigin());
        assertEquals(expected, updated.origin());
        assertEquals(0, new BigDecimal("3").compareTo(updated.quantity()));
        assertEquals(expected, reservations.findById(ofTheReport.id()).origin());
    }

    /** Un segundo consumo de la misma reserva es un 422 y no escribe nada: ni otra salida ni otro descuento. */
    @Test
    void aSecondConsumeOfTheSameReservationIsRefusedAndWritesNothing() {
        Stock stock = ledgerStock("10.000000");
        ReservationServiceImpl reservations = reservationService();
        UUID reservationId = reservations.create(new ReservationRequest(stock.material().getId(), stock.warehouse().getId(),
                stock.project().getId(), new BigDecimal("4.000000"), null), null).id();
        reservations.consume(reservationId);
        entityManager.flush();
        entityManager.clear();

        assertThrows(ReservationException.class, () -> reservations.consume(reservationId));
        entityManager.clear();

        assertEquals(1, outputsOf(stock).size());
        assertEquals(0, new BigDecimal("6").compareTo(ledgerTotal(stock)));
        assertEquals(0, new BigDecimal("6").compareTo(inventoryBalanceRepository.calculatePhysicalQuantity(
                stock.material().getId(), stock.warehouse().getId(), BigDecimal.ZERO)));
    }

    /**
     * Dos transiciones de la misma reserva a la vez, con dos transacciones de verdad: una liberación
     * que aún no ha confirmado y un consumo que llega mientras tanto. El consumo espera en la fila de
     * la reserva y, cuando la liberación confirma, la lee ya liberada: 422, sin salida y sin descontar
     * nada. Hay otra reserva activa, y mayor, del mismo material y almacén a propósito: sin el bloqueo, el
     * consumo leía la reserva todavía activa, y lo reservado por la otra dejaba pasar su descuento
     * (el saldo solo exige {@code reserved_quantity >= cantidad}), así que lo reservado bajaba dos
     * veces y el físico una, con su salida.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void twoTransitionsOfTheSameReservationAtOnceLetOnlyTheFirstOneThrough() throws Exception {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Stock stock = transaction.execute(status -> {
            Material material = persist(material("MAT-RACE-" + suffix));
            Warehouse warehouse = persist(Warehouse.builder().code("WH-RACE-" + suffix).name("Warehouse RACE").build());
            Project project = persist(Project.builder().code("PRJ-RACE-" + suffix).name("Project RACE").build());
            entityManager.flush();
            stockMovementService().registerEntry(new StockMovementEntryRequest(material.getId(), warehouse.getId(), null,
                    new BigDecimal("10.000000"), null, "ALB-000001", null));
            return new Stock(material, warehouse, project);
        });
        CountDownLatch released = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            UUID contended = transaction.execute(status -> reserve(stock, "4.000000"));
            transaction.execute(status -> reserve(stock, "5.000000"));

            Future<ReservationResponse> release = executor.submit(() -> transaction.execute(status -> {
                ReservationResponse response = reservationService().release(contended);
                entityManager.flush();
                released.countDown();
                await(commit);
                return response;
            }));
            assertTrue(released.await(10, TimeUnit.SECONDS));
            Future<ReservationResponse> consume = executor.submit(
                    () -> transaction.execute(status -> reservationService().consume(contended)));
            Thread.sleep(300);
            assertFalse(consume.isDone(), "the consume must wait on the reservation row while the release is open");

            commit.countDown();

            assertEquals(ReservationStatusDto.RELEASED, release.get(10, TimeUnit.SECONDS).status());
            ExecutionException refused = assertThrows(ExecutionException.class, () -> consume.get(10, TimeUnit.SECONDS));
            assertInstanceOf(ReservationException.class, refused.getCause());
            transaction.executeWithoutResult(status -> {
                assertEquals(ReservationStatusDto.RELEASED, reservationService().findById(contended).status());
                assertEquals(0, outputsOf(stock).size());
                assertEquals(0, new BigDecimal("10").compareTo(ledgerTotal(stock)));
                assertEquals(0, new BigDecimal("10").compareTo(inventoryBalanceRepository.calculatePhysicalQuantity(
                        stock.material().getId(), stock.warehouse().getId(), BigDecimal.ZERO)));
                assertEquals(0, new BigDecimal("5").compareTo(inventoryBalanceRepository.calculateReservedQuantity(
                        stock.material().getId(), stock.warehouse().getId(), BigDecimal.ZERO)));
                assertEquals(0, new BigDecimal("5").compareTo(reservationRepository.calculateActiveReservedQuantity(
                        stock.material().getId(), stock.warehouse().getId(), BigDecimal.ZERO)));
            });
        } finally {
            commit.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
            transaction.executeWithoutResult(status -> deleteCommitted(stock));
        }
    }

    /**
     * Una modificación de una reserva y una salida del mismo material a la vez, con dos transacciones
     * de verdad. La salida tiene ya el material bloqueado y aún no ha tocado el saldo; la modificación
     * llega y espera en el material <b>sin haber tocado el saldo</b>. Entonces la salida escribe el
     * saldo y confirma, y la modificación sigue. Antes la modificación liberaba primero (bloqueando la
     * fila del saldo) y pedía el material después: la salida esperaba el saldo, la modificación el
     * material, y PostgreSQL abortaba una de las dos por interbloqueo.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void anUpdateOfAReservationAndAnOutputOfTheSameMaterialAtOnceBothEndWithoutDeadlock() throws Exception {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Stock stock = transaction.execute(status -> {
            Material material = persist(material("MAT-DLK-" + suffix));
            Warehouse warehouse = persist(Warehouse.builder().code("WH-DLK-" + suffix).name("Warehouse DLK").build());
            Project project = persist(Project.builder().code("PRJ-DLK-" + suffix).name("Project DLK").build());
            entityManager.flush();
            stockMovementService().registerEntry(new StockMovementEntryRequest(material.getId(), warehouse.getId(), null,
                    new BigDecimal("10.000000"), null, "ALB-000001", null));
            return new Stock(material, warehouse, project);
        });
        CountDownLatch materialLocked = new CountDownLatch(1);
        CountDownLatch writeTheOutput = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            UUID reservationId = transaction.execute(status -> reserve(stock, "4.000000"));

            Future<StockMovementResponse> output = executor.submit(() -> transaction.execute(status -> {
                materialRepository.findByIdForUpdate(stock.material().getId()).orElseThrow();
                materialLocked.countDown();
                await(writeTheOutput);
                StockMovementResponse response = stockMovementService().registerOutput(new StockMovementOutputRequest(
                        stock.material().getId(), stock.warehouse().getId(), null, null, new BigDecimal("3.000000"), null, null, null), null);
                entityManager.flush();
                return response;
            }));
            assertTrue(materialLocked.await(10, TimeUnit.SECONDS));
            Future<ReservationResponse> update = executor.submit(() -> transaction.execute(status -> reservationService().update(
                    reservationId, new ReservationUpdateRequest(stock.warehouse().getId(), stock.project().getId(), new BigDecimal("5.000000")))));
            Thread.sleep(300);
            assertFalse(update.isDone(), "the update must wait on the material row while the output holds it");

            writeTheOutput.countDown();

            assertNotNull(output.get(10, TimeUnit.SECONDS));
            assertEquals(0, new BigDecimal("5").compareTo(update.get(10, TimeUnit.SECONDS).quantity()));
            transaction.executeWithoutResult(status -> {
                UUID materialId = stock.material().getId();
                UUID warehouseId = stock.warehouse().getId();
                assertEquals(1, outputsOf(stock).size());
                assertEquals(0, new BigDecimal("7").compareTo(ledgerTotal(stock)));
                assertEquals(0, new BigDecimal("7").compareTo(inventoryBalanceRepository.calculatePhysicalQuantity(materialId, warehouseId, BigDecimal.ZERO)));
                assertEquals(0, new BigDecimal("5").compareTo(inventoryBalanceRepository.calculateReservedQuantity(materialId, warehouseId, BigDecimal.ZERO)));
                assertEquals(0, new BigDecimal("2").compareTo(inventoryBalanceRepository.calculateAvailableQuantity(materialId, warehouseId, BigDecimal.ZERO)));
                assertEquals(0, new BigDecimal("5").compareTo(reservationRepository.calculateActiveReservedQuantity(materialId, warehouseId, BigDecimal.ZERO)));
            });
        } finally {
            writeTheOutput.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
            transaction.executeWithoutResult(status -> deleteCommitted(stock));
        }
    }

    private UUID reserve(Stock stock, String quantity) {
        return reservationService().create(new ReservationRequest(stock.material().getId(), stock.warehouse().getId(),
                stock.project().getId(), new BigDecimal(quantity), null), null).id();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Lo que confirmó el test con transacciones de verdad no se queda en la base que comparten todas las clases. */
    private void deleteCommitted(Stock stock) {
        UUID materialId = stock.material().getId();
        List.of("delete from stock_movement where material_id = :id",
                        "delete from reservation_aud where material_id = :id",
                        "delete from reservation where material_id = :id",
                        "delete from inventory_balance where material_id = :id",
                        "delete from material_aud where id = :id",
                        "delete from material where id = :id")
                .forEach(sql -> entityManager.createNativeQuery(sql).setParameter("id", materialId).executeUpdate());
        Map.of("warehouse", stock.warehouse().getId(), "project", stock.project().getId()).forEach((table, id) -> {
            entityManager.createNativeQuery("delete from " + table + "_aud where id = :id").setParameter("id", id).executeUpdate();
            entityManager.createNativeQuery("delete from " + table + " where id = :id").setParameter("id", id).executeUpdate();
        });
    }

    /**
     * La lista de un conjunto se sustituye sobre la restricción única de verdad: A(2) y B(4) pasan a
     * A(3) y C(1), y la línea de A conserva su id; luego, a B(4) sola. Antes la modificación añadía
     * las líneas pedidas a las que había, y A chocaba con uq_assembly_component_assembly_material
     * (500). La respuesta ya lleva el id de la línea nueva: el servicio hace flush antes de mapearla.
     */
    @Test
    void updatingAnAssemblyReplacesItsBomOnTheRealUniqueConstraint() {
        Material a = persist(material("MAT-BOM-A"));
        Material b = persist(material("MAT-BOM-B"));
        Material c = persist(material("MAT-BOM-C"));
        entityManager.flush();
        AssemblyServiceImpl assemblies = assemblyService();
        AssemblyResponse created = assemblies.create(new AssemblyRequest("ASM-BOM", "Cantilever", List.of(line(a, "2"), line(b, "4"))));
        entityManager.flush();
        entityManager.clear();

        AssemblyResponse updated = assemblies.update(created.id(),
                new AssemblyUpdateRequest("ASM-BOM", "Cantilever", true, List.of(line(a, "3"), line(c, "1"))));
        entityManager.flush();
        entityManager.clear();

        assertEquals(Map.of(a.getId(), new BigDecimal("3"), c.getId(), new BigDecimal("1")), bom(created.id()));
        assertEquals(lineOf(created, a), lineOf(updated, a));
        assertNotNull(lineOf(updated, c));

        assemblies.update(created.id(), new AssemblyUpdateRequest("ASM-BOM", "Cantilever", true, List.of(line(b, "4"))));
        entityManager.flush();
        entityManager.clear();

        assertEquals(Map.of(b.getId(), new BigDecimal("4")), bom(created.id()));
    }

    /** Material, almacén y proyecto dados de alta, con {@code physical} en el almacén y nada reservado. */
    private Stock stock(String physical) {
        Material material = persist(Material.builder().code("MAT-IDEM").name("Contact wire")
                .unitOfMeasure("m").minimumStockLevel(BigDecimal.ZERO).build());
        Warehouse warehouse = persist(Warehouse.builder().code("WH-IDEM").name("Warehouse IDEM").build());
        Project project = persist(Project.builder().code("PRJ-IDEM").name("Project IDEM").build());
        entityManager.flush();
        inventoryBalanceRepository.insertZeroBalanceIfMissing(material.getId(), warehouse.getId(), CALLER);
        inventoryBalanceRepository.increasePhysical(material.getId(), warehouse.getId(), new BigDecimal(physical), CALLER);
        entityManager.clear();
        return new Stock(material, warehouse, project);
    }

    private <T> T persist(T entity) {
        entityManager.persist(entity);
        return entity;
    }

    /**
     * Como {@link #stock}, pero el físico entra por el libro ({@code registerEntry}) en vez de
     * escribirse en el saldo a mano: así el libro y el saldo empiezan cuadrando.
     */
    private Stock ledgerStock(String physical) {
        Material material = persist(material("MAT-LEDGER"));
        Warehouse warehouse = persist(Warehouse.builder().code("WH-LEDGER").name("Warehouse LEDGER").build());
        Project project = persist(Project.builder().code("PRJ-LEDGER").name("Project LEDGER").build());
        entityManager.flush();
        stockMovementService().registerEntry(new StockMovementEntryRequest(material.getId(), warehouse.getId(), null,
                new BigDecimal(physical), null, "ALB-000001", null));
        entityManager.flush();
        entityManager.clear();
        return new Stock(material, warehouse, project);
    }

    private List<StockMovement> outputsOf(Stock stock) {
        return stockMovementRepository.findAll(StockMovementSpecification.materialIdEquals(stock.material().getId())
                .and(StockMovementSpecification.typeEquals(StockMovementType.OUTPUT)));
    }

    /** Lo que suma el libro del material, cada apunte con su signo. */
    private BigDecimal ledgerTotal(Stock stock) {
        return stockMovementRepository.findAll(StockMovementSpecification.materialIdEquals(stock.material().getId())).stream()
                .map(StockMovement::signedQuantity)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** Cada línea de la lista de materiales guardada, por material, sin los ceros de la escala. */
    private Map<UUID, BigDecimal> bom(UUID assemblyId) {
        return assemblyRepository.findWithComponentsById(assemblyId).orElseThrow().getComponents().stream()
                .collect(Collectors.toMap(component -> component.getMaterial().getId(),
                        component -> component.getQuantity().stripTrailingZeros()));
    }

    private static UUID lineOf(AssemblyResponse assembly, Material material) {
        return assembly.components().stream()
                .filter(component -> component.material().id().equals(material.getId()))
                .findFirst()
                .orElseThrow()
                .id();
    }

    private static AssemblyComponentRequest line(Material material, String quantity) {
        return new AssemblyComponentRequest(material.getId(), new BigDecimal(quantity));
    }

    private static Material material(String code) {
        return Material.builder().code(code).name("Material " + code).unitOfMeasure("unit").minimumStockLevel(BigDecimal.ZERO).build();
    }

    /** Los servicios de verdad, montados a mano como el resto de la clase, con los mappers generados. */
    private ReservationServiceImpl reservationService() {
        return new ReservationServiceImpl(reservationRepository, reservationMapper(), mock(EntityAuditService.class),
                reservationEngine(), new EntityReferenceFactory(), idempotentRequestService(), stockMovementService());
    }

    private StockMovementServiceImpl stockMovementService() {
        AuditableMapper auditable = new AuditableMapperImpl();
        EntityReferenceFactory references = new EntityReferenceFactory();
        StockMovementMapper mapper = new StockMovementMapperImpl(auditable, new MaterialMapperImpl(auditable, references),
                new WarehouseMapperImpl(auditable, references), new SupplierMapperImpl(auditable, references),
                new ProjectMapperImpl(auditable, references), reservationMapper(), new OriginMapperImpl(), new StockMovementTypeMapperImpl(), references);
        return new StockMovementServiceImpl(stockMovementRepository, materialRepository, warehouseRepository, supplierRepository,
                projectRepository, reservationRepository, mapper, balanceService(), validationService(), reservationEngine(),
                idempotentRequestService(), new NoOpDomainEventPublisher());
    }

    private AssemblyServiceImpl assemblyService() {
        AuditableMapper auditable = new AuditableMapperImpl();
        EntityReferenceFactory references = new EntityReferenceFactory();
        return new AssemblyServiceImpl(assemblyRepository, materialRepository,
                new AssemblyMapperImpl(auditable, new MaterialMapperImpl(auditable, references), references),
                mock(EntityAuditService.class), validationService(), mock(BOMCalculationService.class), mock(CacheInvalidator.class));
    }

    private ReservationEngineImpl reservationEngine() {
        return new ReservationEngineImpl(reservationRepository, materialRepository, warehouseRepository, projectRepository,
                balanceService(), validationService(), new NoOpDomainEventPublisher());
    }

    private InventoryBalanceServiceImpl balanceService() {
        return new InventoryBalanceServiceImpl(inventoryBalanceRepository, materialRepository, new NoOpDomainEventPublisher(), () -> Optional.of(CALLER));
    }

    private InventoryValidationServiceImpl validationService() {
        return new InventoryValidationServiceImpl(materialRepository, assemblyRepository, warehouseRepository,
                supplierRepository, projectRepository);
    }

    private IdempotentRequestServiceImpl idempotentRequestService() {
        return new IdempotentRequestServiceImpl(idempotentRequestRepository, () -> Optional.of(CALLER));
    }

    private static ReservationMapper reservationMapper() {
        AuditableMapper auditable = new AuditableMapperImpl();
        EntityReferenceFactory references = new EntityReferenceFactory();
        return new ReservationMapperImpl(auditable, new MaterialMapperImpl(auditable, references),
                new WarehouseMapperImpl(auditable, references), new ProjectMapperImpl(auditable, references),
                new ReservationStatusMapperImpl(), new OriginMapperImpl(), references);
    }

    private record Stock(Material material, Warehouse warehouse, Project project) {
    }

    private static MasterDataChangedMessage executionPackageCreated() {
        return new MasterDataChangedMessage(
                UUID.fromString(MESSAGE_ID),
                "execution-package-42",
                "mto-configuration",
                Instant.parse("2026-09-01T10:15:30Z"),
                "MASTER_DATA_EXECUTION_PACKAGE_CREATED",
                new MasterDataChangedEvent(MasterDataEntityNames.EXECUTION_PACKAGE, "42",
                        MasterDataOperation.CREATED,
                        Map.of("id", 42, "name", "Tramo Sants-Sagrera", "enabled", true,
                                "length", 12_500L, "startDate", "2026-01-15")),
                "hash");
    }

    private static InboxMessageCommand command() {
        return new InboxMessageCommand(MESSAGE_ID, SOURCE_SERVICE, "MASTER_DATA_STATION_UPDATED", "station",
                "42", "mto.master-data.exchange", "mto.master-data.station.updated",
                "mto.stock.master-data.queue", "9f2c1b0d", PAYLOAD, 10L);
    }

    private InboxMessage reload() {
        entityManager.clear();
        return inboxMessageRepository.findByMessageIdAndSourceService(MESSAGE_ID, SOURCE_SERVICE).orElseThrow();
    }
}
