package com.alejandro.mtostock.infrastructure.persistence.repository;

import com.alejandro.mtostock.infrastructure.persistence.entity.Assembly;
import com.alejandro.mtostock.infrastructure.persistence.entity.AssemblyComponent;
import com.alejandro.mtostock.infrastructure.persistence.entity.AuditableEntity;
import com.alejandro.mtostock.infrastructure.persistence.entity.IdempotentOperation;
import com.alejandro.mtostock.infrastructure.persistence.entity.IdempotentRequest;
import com.alejandro.mtostock.infrastructure.persistence.entity.InventoryBalance;
import com.alejandro.mtostock.infrastructure.persistence.entity.Material;
import com.alejandro.mtostock.infrastructure.persistence.entity.Origin;
import com.alejandro.mtostock.infrastructure.persistence.entity.OriginType;
import com.alejandro.mtostock.infrastructure.persistence.entity.Project;
import com.alejandro.mtostock.infrastructure.persistence.entity.Reservation;
import com.alejandro.mtostock.infrastructure.persistence.entity.ReservationStatus;
import com.alejandro.mtostock.infrastructure.persistence.entity.StockMovement;
import com.alejandro.mtostock.infrastructure.persistence.entity.StockMovementType;
import com.alejandro.mtostock.infrastructure.persistence.entity.Supplier;
import com.alejandro.mtostock.infrastructure.persistence.entity.Warehouse;
import com.alejandro.mtostock.infrastructure.persistence.specification.AssemblySpecification;
import com.alejandro.mtostock.infrastructure.persistence.specification.MaterialSpecification;
import com.alejandro.mtostock.infrastructure.persistence.specification.ProjectSpecification;
import com.alejandro.mtostock.infrastructure.persistence.specification.ReservationSpecification;
import com.alejandro.mtostock.infrastructure.persistence.specification.StockMovementSpecification;
import com.alejandro.mtostock.infrastructure.persistence.specification.SupplierSpecification;
import com.alejandro.mtostock.infrastructure.persistence.specification.WarehouseSpecification;
import com.alejandro.mtostock.application.dto.error.ApiErrorResponse;
import com.alejandro.mtostock.infrastructure.web.exception.GlobalExceptionHandler;
import com.alejandro.mtostock.support.PostgreSQLTestContainer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import org.hibernate.Session;
import org.hibernate.query.sqm.PathElementException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.data.core.PropertyReferenceException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
class InventoryRepositoryDataJpaTest extends PostgreSQLTestContainer {

    @DynamicPropertySource
    static void postgreSQLProperties(DynamicPropertyRegistry registry) {
        registerPostgreSQLProperties(registry);
    }

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private MaterialRepository materialRepository;

    @Autowired
    private WarehouseRepository warehouseRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private SupplierRepository supplierRepository;

    @Autowired
    private AssemblyRepository assemblyRepository;

    @Autowired
    private StockMovementRepository stockMovementRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private IdempotentRequestRepository idempotentRequestRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /**
     * Lo que lanza de verdad una lista con un {@code sort} que no puede ordenar, que es lo que
     * {@code GlobalExceptionHandler} convierte en 400: lo que la entidad no tiene (tampoco lo que solo
     * calcula la respuesta, como {@code signedQuantity}, ni un tramo de una ruta anidada) lo rechaza
     * Spring Data con {@link PropertyReferenceException}; lo que es un metodo de la clase y no una
     * columna ({@code active} de una reserva) pasa ese filtro y lo rechaza Hibernate, envuelto en
     * {@link InvalidDataAccessApiUsageException}. Si una actualizacion cambia estas excepciones, el
     * 400 volveria a ser un 500 sin que el test del manejador lo notara.
     */
    @Test
    void aSortTheListCannotOrderByFailsWithTheTwoExceptionsTheHandlerTurnsIntoABadRequest() {
        assertThrows(PropertyReferenceException.class, () -> reservationRepository.findAll(
                ReservationSpecification.statusEquals(ReservationStatus.ACTIVE), PageRequest.of(0, 5, Sort.by("nope"))));
        assertThrows(PropertyReferenceException.class, () -> reservationRepository.findAll(
                ReservationSpecification.statusEquals(ReservationStatus.ACTIVE), PageRequest.of(0, 5, Sort.by("material.nope"))));
        assertThrows(PropertyReferenceException.class, () -> stockMovementRepository.findAll(
                StockMovementSpecification.typeEquals(StockMovementType.OUTPUT), PageRequest.of(0, 5, Sort.by("signedQuantity"))));

        InvalidDataAccessApiUsageException derived = assertThrows(InvalidDataAccessApiUsageException.class,
                () -> reservationRepository.findAll(
                        ReservationSpecification.statusEquals(ReservationStatus.ACTIVE), PageRequest.of(0, 5, Sort.by("active"))));
        assertTrue(derived.getCause() instanceof PathElementException);

        assertTrue(reservationRepository.findAll(ReservationSpecification.statusEquals(ReservationStatus.ACTIVE),
                PageRequest.of(0, 5, Sort.by("material.code", "id"))).getTotalElements() >= 0);
    }

    /**
     * Por que una referencia externa en blanco se lee como "sin referencia" en la peticion: la
     * columna admite {@code null} y rechaza el blanco, y esa restriccion llegaba como un 500.
     */
    @Test
    void aBlankExternalReferenceIsRefusedByTheColumnAndNoReferenceIsNot() {
        Material material = persist(material("MAT-BLANK-REF", "Material with a blank reference"));
        Warehouse warehouse = persist(warehouse("WH-BLANK-REF"));
        StockMovement without = movement(material, warehouse, null, StockMovementType.ENTRY, "1.000000", Instant.parse("2026-08-01T10:00:00Z"));
        persist(without);
        entityManager.flush();

        StockMovement blank = movement(material, warehouse, null, StockMovementType.ENTRY, "1.000000", Instant.parse("2026-08-01T10:00:00Z"));
        blank.setExternalReference("   ");
        entityManager.persist(blank);
        assertThrows(PersistenceException.class, () -> entityManager.flush());
    }

    /**
     * Dos altas a la vez del mismo codigo pasan las dos la comprobacion previa
     * ({@code existsByCodeIgnoreCase}) y la segunda choca con la clave unica: es un conflicto de
     * quien llama, no un fallo del servicio. El manejador lo dice con el codigo de codigo repetido
     * de su recurso, que saca del NOMBRE de la restriccion violada, y con el generico para una
     * clave unica que no es de un codigo. Una violacion que no es de clave unica (aqui un CHECK)
     * sigue siendo un 500: es un fallo de verdad y no se esconde.
     */
    @Test
    void aDuplicateInsertOnAUniqueKeyIsAConflictWithTheCodeOfItsResourceAndAnyOtherViolationStaysAServerError() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/inventory/materials");
        // Codigos al azar y cada escritura confirmada: la base es compartida, y un duplicado contra
        // una fila sin confirmar esperaria a su transaccion en vez de fallar.
        String suffix = UUID.randomUUID().toString();
        try {
            Material component = inNewTransaction(() -> materialRepository.saveAndFlush(audited(material("MAT-DUP-" + suffix, "First"))));
            Warehouse warehouse = inNewTransaction(() -> warehouseRepository.saveAndFlush(audited(warehouse("WH-DUP-" + suffix))));
            inNewTransaction(() -> supplierRepository.saveAndFlush(audited(Supplier.builder().code("SUP-DUP-" + suffix).name("First").build())));
            inNewTransaction(() -> projectRepository.saveAndFlush(audited(project("PRJ-DUP-" + suffix))));
            inNewTransaction(() -> assemblyRepository.saveAndFlush(audited(assembly("ASM-DUP-" + suffix, component))));

            assertEquals("MAT-409", conflictCode(handler, request, () -> materialRepository.saveAndFlush(audited(material("MAT-DUP-" + suffix, "Second")))));
            assertEquals("WH-409", conflictCode(handler, request, () -> warehouseRepository.saveAndFlush(audited(warehouse("WH-DUP-" + suffix)))));
            assertEquals("SUP-409", conflictCode(handler, request,
                    () -> supplierRepository.saveAndFlush(audited(Supplier.builder().code("SUP-DUP-" + suffix).name("Second").build()))));
            assertEquals("PRJ-409", conflictCode(handler, request, () -> projectRepository.saveAndFlush(audited(project("PRJ-DUP-" + suffix)))));
            assertEquals("ASM-409", conflictCode(handler, request, () -> assemblyRepository.saveAndFlush(audited(assembly("ASM-DUP-" + suffix, component)))));

            // Una clave unica que no es la de un codigo (un material dos veces en un conjunto): el generico.
            assertEquals("APP-409", conflictCode(handler, request, () -> {
                Assembly repeated = assembly("ASM-DUP-BOM-" + suffix, component);
                AssemblyComponent again = AssemblyComponent.builder().material(component).quantity(BigDecimal.ONE).build();
                audit(again);
                repeated.addComponent(again);
                assemblyRepository.saveAndFlush(audited(repeated));
            }));

            // Un CHECK (la referencia externa en blanco) no es un conflicto de quien llama.
            DataIntegrityViolationException check = assertThrows(DataIntegrityViolationException.class,
                    () -> inNewTransaction(() -> {
                        StockMovement blank = movement(component, warehouse, null, StockMovementType.ENTRY, "1.000000", Instant.parse("2026-08-01T10:00:00Z"));
                        blank.setExternalReference("   ");
                        return stockMovementRepository.saveAndFlush(audited(blank));
                    }));
            ResponseEntity<ApiErrorResponse> fault = handler.handleDataIntegrityViolation(check, request);
            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, fault.getStatusCode());
            assertEquals("APP-500", fault.getBody().errorCode());
            assertFalse(fault.getBody().message().contains("chk_"));
        } finally {
            // Las demas pruebas de la clase cuentan filas: lo confirmado aqui se quita.
            inNewTransaction(() -> {
                for (String table : List.of("assembly_component", "assembly", "supplier", "project", "warehouse", "material")) {
                    String column = table.equals("assembly_component") ? "assembly_id in (select id from assembly where code like :code)" : "code like :code";
                    entityManager.createNativeQuery("delete from " + table + " where " + column)
                            .setParameter("code", "%-" + suffix)
                            .executeUpdate();
                }
                return null;
            });
        }
    }

    /** Cada intento en su transaccion: una sentencia que falla deja abortada la de PostgreSQL. */
    private String conflictCode(GlobalExceptionHandler handler, MockHttpServletRequest request, Runnable duplicate) {
        DataIntegrityViolationException violation = assertThrows(DataIntegrityViolationException.class,
                () -> inNewTransaction(() -> {
                    duplicate.run();
                    return null;
                }));
        ResponseEntity<ApiErrorResponse> response = handler.handleDataIntegrityViolation(violation, request);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("CONFLICT", response.getBody().error());
        assertFalse(response.getBody().message().contains("uq_"), "el nombre de la restriccion no sale");
        return response.getBody().errorCode();
    }

    private <T> T inNewTransaction(java.util.function.Supplier<T> work) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(DefaultTransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template.execute(status -> work.get());
    }

    @Test
    void specificationsFilterMaterialsAssembliesReservationsAndMovements() {
        Material material = persist(material("MAT-FILTER", "Copper contact wire"));
        Material inactiveMaterial = persist(material("MAT-INACTIVE", "Inactive material"));
        inactiveMaterial.setActive(false);
        Warehouse warehouse = persist(warehouse("WH-FILTER"));
        Project project = persist(project("PRJ-FILTER"));
        Assembly assembly = persist(assembly("ASM-FILTER", material));
        Reservation reservation = persist(reservation(material, warehouse, project, "2.000000", ReservationStatus.ACTIVE));
        persist(movement(material, warehouse, project, StockMovementType.ENTRY, "10.000000", Instant.parse("2026-08-01T10:00:00Z")));
        persist(movement(material, warehouse, project, StockMovementType.OUTPUT, "3.000000", Instant.parse("2026-08-01T11:00:00Z")));
        flushAndClear();

        assertEquals(1, materialRepository.findAll(MaterialSpecification.codeContains("filter")
                .and(MaterialSpecification.activeEquals(true))).size());
        assertEquals(1, assemblyRepository.findAll(AssemblySpecification.nameContains("assembly")
                .and(AssemblySpecification.activeEquals(true))).size());
        assertEquals(reservation.getId(), reservationRepository.findAll(ReservationSpecification.warehouseIdEquals(warehouse.getId())
                .and(ReservationSpecification.projectIdEquals(project.getId()))
                .and(ReservationSpecification.statusEquals(ReservationStatus.ACTIVE))).getFirst().getId());
        assertEquals(1, stockMovementRepository.findAll(StockMovementSpecification.materialIdEquals(material.getId())
                .and(StockMovementSpecification.typeEquals(StockMovementType.OUTPUT))).size());
        assertTrue(assemblyRepository.findWithComponentsById(assembly.getId()).orElseThrow().getComponents().stream()
                .anyMatch(component -> component.getMaterial().getCode().equals("MAT-FILTER")));
    }

    /**
     * Las tres listas que pintan asociaciones perezosas de cada fila no hacen una consulta por fila.
     * Cada fila lleva aqui su propio material, almacen, proveedor, proyecto, reserva y apunte
     * relacionado, que es el peor caso, y las respuestas las arman los mappers de verdad, que son los
     * que recorren las asociaciones. Con {@code default_batch_fetch_size} es una consulta por tipo de
     * asociacion; sin el, los movimientos de esta pagina eran mas de setenta.
     */
    @Test
    void aPageOfMovementsReservationsOrAssembliesDoesNotTakeAStatementPerRow() {
        int rows = 12;
        Instant first = Instant.parse("2099-03-01T00:00:00Z");
        String suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        StockMovement previous = null;
        for (int i = 0; i < rows; i++) {
            Material material = persist(material("NP1-" + suffix + "-" + i, "N+1 material " + i));
            Material second = persist(material("NP1-" + suffix + "-B" + i, "N+1 second material " + i));
            Warehouse warehouse = persist(warehouse("NP1-" + suffix + "-" + i));
            Project project = persist(project("NP1-" + suffix + "-" + i));
            Supplier supplier = persist(Supplier.builder().code("NP1-" + suffix + "-" + i).name("N+1 supplier " + i).build());
            Reservation reservation = persist(reservation(material, warehouse, project, "1.000000", ReservationStatus.ACTIVE));
            StockMovement movement = movement(material, warehouse, project, StockMovementType.OUTPUT, "1.000000", first.plusSeconds(i));
            movement.setSupplier(supplier);
            movement.setReservation(reservation);
            movement.setRelatedMovement(previous);
            previous = persist(movement);
            Assembly assembly = assembly("NP1-" + suffix + "-" + i, material);
            AssemblyComponent other = AssemblyComponent.builder().material(second).quantity(new BigDecimal("1.000000")).build();
            audit(other);
            assembly.addComponent(other);
            persist(assembly);
        }
        flushAndClear();

        org.hibernate.stat.Statistics statistics = entityManager.getEntityManagerFactory()
                .unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean statisticsWereEnabled = statistics.isStatisticsEnabled();
        try (var mappers = new org.springframework.context.annotation.AnnotationConfigApplicationContext(
                com.alejandro.mtostock.infrastructure.persistence.entity.EntityReferenceFactory.class,
                com.alejandro.mtostock.application.mapper.AuditableMapperImpl.class,
                com.alejandro.mtostock.application.mapper.MaterialMapperImpl.class,
                com.alejandro.mtostock.application.mapper.WarehouseMapperImpl.class,
                com.alejandro.mtostock.application.mapper.SupplierMapperImpl.class,
                com.alejandro.mtostock.application.mapper.ProjectMapperImpl.class,
                com.alejandro.mtostock.application.mapper.ReservationStatusMapperImpl.class,
                com.alejandro.mtostock.application.mapper.OriginMapperImpl.class,
                com.alejandro.mtostock.application.mapper.StockMovementTypeMapperImpl.class,
                com.alejandro.mtostock.application.mapper.ReservationMapperImpl.class,
                com.alejandro.mtostock.application.mapper.StockMovementMapperImpl.class,
                com.alejandro.mtostock.application.mapper.AssemblyMapperImpl.class)) {
            PageRequest page = PageRequest.of(0, 50, Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.asc("id")));
            statistics.setStatisticsEnabled(true);

            statistics.clear();
            var movements = mappers.getBean(com.alejandro.mtostock.application.mapper.StockMovementMapper.class).toPageResponse(
                    stockMovementRepository.findAll(StockMovementSpecification.occurredAtFrom(first)
                            .and(StockMovementSpecification.occurredAtTo(first.plusSeconds(rows))), page));
            long forTheMovements = statistics.getPrepareStatementCount();
            assertEquals(rows, movements.content().size());
            assertEquals(rows, movements.content().stream().map(movement -> movement.material().code()).distinct().count());
            assertEquals(rows, movements.content().stream().map(movement -> movement.warehouse().code()).distinct().count());
            assertEquals(rows, movements.content().stream().map(movement -> movement.supplier().code()).distinct().count());
            assertEquals(rows, movements.content().stream().map(movement -> movement.project().code()).distinct().count());
            assertEquals(rows, movements.content().stream().map(movement -> movement.reservation().id()).distinct().count());
            assertEquals(rows - 1, movements.content().stream().filter(movement -> movement.relatedMovement() != null).count());

            entityManager.clear();
            statistics.clear();
            var reservations = mappers.getBean(com.alejandro.mtostock.application.mapper.ReservationMapper.class).toPageResponse(
                    reservationRepository.findAll((root, query, builder) -> builder.like(root.get("project").get("code"), "NP1-" + suffix + "-%"),
                            PageRequest.of(0, 50, Sort.by(Sort.Order.desc("reservedAt"), Sort.Order.asc("id")))));
            long forTheReservations = statistics.getPrepareStatementCount();
            assertEquals(rows, reservations.content().size());
            assertEquals(rows, reservations.content().stream().map(reservation -> reservation.material().code()).distinct().count());
            assertEquals(rows, reservations.content().stream().map(reservation -> reservation.warehouse().code()).distinct().count());

            entityManager.clear();
            statistics.clear();
            var assemblies = mappers.getBean(com.alejandro.mtostock.application.mapper.AssemblyMapper.class).toPageResponse(
                    assemblyRepository.findAll(AssemblySpecification.codeContains("NP1-" + suffix + "-"),
                            PageRequest.of(0, 50, Sort.by("code", "id"))));
            long forTheAssemblies = statistics.getPrepareStatementCount();
            assertEquals(rows, assemblies.content().size());
            assertEquals(2 * rows, assemblies.content().stream()
                    .flatMap(assembly -> assembly.components().stream()).map(component -> component.material().code()).distinct().count());

            assertTrue(forTheMovements > 0 && forTheReservations > 0 && forTheAssemblies > 0, "The statistics counted the statements");
            assertTrue(forTheMovements <= 8, "A page of " + rows + " movements took " + forTheMovements + " statements: one per row is an N+1");
            assertTrue(forTheReservations <= 5, "A page of " + rows + " reservations took " + forTheReservations + " statements: one per row is an N+1");
            assertTrue(forTheAssemblies <= 4, "A page of " + rows + " assemblies took " + forTheAssemblies + " statements: one per row is an N+1");
        } finally {
            statistics.setStatisticsEnabled(statisticsWereEnabled);
        }
    }

    /**
     * Los indices de {@code V12}, con su definicion: el del libro en su orden, el del libro de un
     * material sin almacen, los dos de la lista de reservas, y que los dos de {@code inventory_balance}
     * que repetian su clave unica ya no estan (la clave unica y el de la clave ajena del almacen, si). Y
     * los de {@code V13}: el libro y las reservas de un proyecto en su orden; el del proyecto a secas
     * del libro, que el nuevo cubre, ya no esta.
     */
    @Test
    void theListsThatGrowHaveTheirIndexesAndTheBalanceKeepsOnlyTheOnesItNeeds() {
        java.util.Map<String, String> indexes = new java.util.HashMap<>();
        for (Object row : entityManager.createNativeQuery("""
                select indexname, indexdef from pg_indexes
                 where schemaname = current_schema()
                   and tablename in ('stock_movement', 'reservation', 'inventory_balance')
                """).getResultList()) {
            Object[] columns = (Object[]) row;
            indexes.put((String) columns[0], (String) columns[1]);
        }

        assertTrue(indexes.get("idx_stock_movement_occurred_at").endsWith("(occurred_at DESC, id)"), indexes.get("idx_stock_movement_occurred_at"));
        assertTrue(indexes.get("idx_stock_movement_material_occurred_at").endsWith("(material_id, occurred_at DESC, id)"),
                indexes.get("idx_stock_movement_material_occurred_at"));
        assertTrue(indexes.containsKey("idx_stock_movement_material_warehouse_occurred_at"), "Still the one of a material in a warehouse");
        assertTrue(indexes.get("idx_reservation_reserved_at").endsWith("(reserved_at DESC, id)"), indexes.get("idx_reservation_reserved_at"));
        assertTrue(indexes.get("idx_reservation_material_id").endsWith("(material_id)"), indexes.get("idx_reservation_material_id"));
        assertFalse(indexes.get("idx_reservation_material_id").contains("WHERE"), "Every status, not only the active ones");

        assertTrue(indexes.get("idx_stock_movement_project_occurred_at")
                        .endsWith("(project_id, occurred_at DESC, id) WHERE (project_id IS NOT NULL)"),
                indexes.get("idx_stock_movement_project_occurred_at"));
        assertFalse(indexes.containsKey("idx_stock_movement_project_id"), "Covered by the one above");
        assertTrue(indexes.get("idx_reservation_project_reserved_at").endsWith("(project_id, reserved_at DESC, id)"),
                indexes.get("idx_reservation_project_reserved_at"));
        assertTrue(indexes.containsKey("idx_reservation_project_status"), "Still the one of a project in a status");

        assertTrue(indexes.get("idx_stock_movement_created_by_occurred_at").endsWith("(created_by, occurred_at DESC, id)"),
                indexes.get("idx_stock_movement_created_by_occurred_at"));

        assertTrue(indexes.get("idx_stock_movement_origin_code_occurred_at")
                        .endsWith("(origin_code, occurred_at DESC, id) WHERE (origin_code IS NOT NULL)"),
                indexes.get("idx_stock_movement_origin_code_occurred_at"));
        assertTrue(indexes.get("idx_reservation_origin_code_reserved_at")
                        .endsWith("(origin_code, reserved_at DESC, id) WHERE (origin_code IS NOT NULL)"),
                indexes.get("idx_reservation_origin_code_reserved_at"));

        assertFalse(indexes.containsKey("idx_inventory_balance_material_id"));
        assertFalse(indexes.containsKey("idx_inventory_balance_material_warehouse"));
        assertTrue(indexes.get("uq_inventory_balance_material_warehouse").contains("UNIQUE"));
        assertTrue(indexes.get("uq_inventory_balance_material_warehouse").endsWith("(material_id, warehouse_id)"));
        assertTrue(indexes.containsKey("idx_inventory_balance_warehouse_id"));
    }

    /**
     * El filtro {@code user} del libro es el nombre de usuario exacto ({@code V14}), no un trozo: lo que
     * antes encontraba «operario» ya no devuelve nada. Se recorta, distingue mayusculas (se compara con
     * {@code created_by} tal cual, que es lo que guarda su indice) y en blanco no filtra.
     */
    @Test
    void theUserFilterOfTheLedgerIsTheExactUsernameAndNoLongerAPieceOfIt() {
        Material material = persist(material("USR-" + UUID.randomUUID().toString().substring(0, 8), "User filter material"));
        Warehouse warehouse = persist(warehouse("USR-" + UUID.randomUUID().toString().substring(0, 8)));
        for (String user : List.of("almacen.operario", "almacen.operario2", "service-account-mto-maintenance-svc")) {
            StockMovement movement = movement(material, warehouse, null, StockMovementType.ENTRY, "1.000000", Instant.parse("2026-08-01T10:00:00Z"));
            audit(movement);
            entityManager.persist(movement);
            entityManager.flush();
            // El usuario se escribe despues de insertar y con SQL: si antes ha arrancado un contexto con la
            // auditoria de JPA, su listener pone el suyo al insertar y pisaria el que se fija en la entidad.
            entityManager.createNativeQuery("update stock_movement set created_by = :user where id = :id")
                    .setParameter("user", user).setParameter("id", movement.getId()).executeUpdate();
        }
        flushAndClear();
        java.util.function.Function<String, List<String>> registeredBy = user -> stockMovementRepository
                .findAll(StockMovementSpecification.materialIdEquals(material.getId()).and(StockMovementSpecification.createdByEquals(user)),
                        PageRequest.of(0, 50, Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.asc("id"))))
                .map(StockMovement::getCreatedBy).getContent();

        assertEquals(List.of("almacen.operario"), registeredBy.apply("almacen.operario"));
        assertEquals(List.of("almacen.operario"), registeredBy.apply("  almacen.operario "), "Trimmed");
        assertEquals(List.of(), registeredBy.apply("operario"), "A piece of the name finds nothing any more");
        assertEquals(List.of(), registeredBy.apply("almacen"));
        assertEquals(List.of(), registeredBy.apply("Almacen.Operario"), "Case-sensitive: compared with the column as it is");
        assertEquals(List.of("service-account-mto-maintenance-svc"), registeredBy.apply("service-account-mto-maintenance-svc"));
        assertEquals(3, registeredBy.apply(" ").size(), "Blank does not filter");
        assertEquals(3, registeredBy.apply(null).size());
    }

    /**
     * El filtro {@code originCode} de las reservas y del libro ({@code V15}) es el codigo exacto de la
     * orden o del parte, como el usuario del libro: recortado, distinguiendo mayusculas, y en blanco no
     * filtra; lo que no tiene origen no sale con ningun codigo. Y lo sirve su indice: la consulta de
     * cada lista en su orden, sin poder recorrer la tabla, sale por el indice parcial del codigo (si la
     * condicion de la consulta no implicara la del indice, PostgreSQL no podria usarlo).
     */
    @Test
    void theOriginCodeFilterIsTheExactCodeOnBothListsAndItsIndexServesIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Material material = persist(material("ORG-" + suffix, "Origin filter material"));
        Warehouse warehouse = persist(warehouse("ORG-" + suffix));
        Project project = persist(project("ORG-" + suffix));
        String orderCode = "MO-" + suffix;
        String reportCode = "PR-" + suffix;
        UUID orderId = UUID.randomUUID();
        Instant at = Instant.parse("2026-08-01T10:00:00Z");
        Reservation ofTheOrder = reservation(material, warehouse, project, "1.000000", ReservationStatus.ACTIVE);
        ofTheOrder.setOrigin(new Origin(OriginType.MAINTENANCE_ORDER, orderId, orderCode));
        persist(ofTheOrder);
        Reservation ofTheReport = reservation(material, warehouse, project, "1.000000", ReservationStatus.ACTIVE);
        ofTheReport.setOrigin(new Origin(OriginType.PRODUCTION_REPORT, UUID.randomUUID(), reportCode));
        persist(ofTheReport);
        persist(reservation(material, warehouse, project, "1.000000", ReservationStatus.ACTIVE));
        StockMovement outputOfTheOrder = movement(material, warehouse, project, StockMovementType.OUTPUT, "1.000000", at);
        outputOfTheOrder.setOrigin(new Origin(OriginType.MAINTENANCE_ORDER, orderId, orderCode));
        persist(outputOfTheOrder);
        StockMovement outputOfTheReport = movement(material, warehouse, project, StockMovementType.OUTPUT, "1.000000", at);
        outputOfTheReport.setOrigin(new Origin(OriginType.PRODUCTION_REPORT, UUID.randomUUID(), reportCode));
        persist(outputOfTheReport);
        persist(movement(material, warehouse, null, StockMovementType.ENTRY, "5.000000", at));
        flushAndClear();
        java.util.function.Function<String, List<UUID>> reservationsOf = code -> reservationRepository
                .findAll(ReservationSpecification.materialIdEquals(material.getId()).and(ReservationSpecification.originCodeEquals(code)),
                        PageRequest.of(0, 50, Sort.by(Sort.Order.desc("reservedAt"), Sort.Order.asc("id"))))
                .map(Reservation::getId).getContent();
        java.util.function.Function<String, List<UUID>> movementsOf = code -> stockMovementRepository
                .findAll(StockMovementSpecification.materialIdEquals(material.getId()).and(StockMovementSpecification.originCodeEquals(code)),
                        PageRequest.of(0, 50, Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.asc("id"))))
                .map(StockMovement::getId).getContent();

        assertEquals(List.of(ofTheOrder.getId()), reservationsOf.apply(orderCode));
        assertEquals(List.of(ofTheOrder.getId()), reservationsOf.apply("  " + orderCode + " "), "Trimmed");
        assertEquals(List.of(ofTheReport.getId()), reservationsOf.apply(reportCode));
        assertEquals(List.of(), reservationsOf.apply("MO-"), "A piece of the code finds nothing");
        assertEquals(List.of(), reservationsOf.apply(orderCode.toLowerCase()), "Case-sensitive");
        assertEquals(3, reservationsOf.apply(" ").size(), "Blank does not filter");
        assertEquals(3, reservationsOf.apply(null).size());
        assertEquals(List.of(outputOfTheOrder.getId()), movementsOf.apply(orderCode));
        assertEquals(List.of(outputOfTheOrder.getId()), movementsOf.apply(" " + orderCode + "  "), "Trimmed");
        assertEquals(List.of(outputOfTheReport.getId()), movementsOf.apply(reportCode));
        assertEquals(List.of(), movementsOf.apply("MO-"));
        assertEquals(List.of(), movementsOf.apply(orderCode.toLowerCase()));
        assertEquals(3, movementsOf.apply(" ").size());
        assertEquals(3, movementsOf.apply(null).size());

        Reservation read = reservationRepository.findById(ofTheOrder.getId()).orElseThrow();
        assertEquals(new Origin(OriginType.MAINTENANCE_ORDER, orderId, orderCode), read.getOrigin());
        assertNull(reservationRepository.findById(reservationsOf.apply(null).stream()
                .filter(id -> !id.equals(ofTheOrder.getId()) && !id.equals(ofTheReport.getId())).findFirst().orElseThrow())
                .orElseThrow().getOrigin(), "Three null columns are no origin");

        entityManager.createNativeQuery("set local enable_seqscan = off").executeUpdate();
        assertTrue(plan("select id from reservation where origin_code = '" + orderCode + "' order by reserved_at desc, id limit 20")
                .contains("idx_reservation_origin_code_reserved_at"));
        assertTrue(plan("select id from stock_movement where origin_code = '" + orderCode + "' order by occurred_at desc, id limit 20")
                .contains("idx_stock_movement_origin_code_occurred_at"));
        assertTrue(plan("select count(id) from stock_movement where origin_code = '" + orderCode + "'")
                .contains("idx_stock_movement_origin_code_occurred_at"));
    }

    /**
     * O van los tres o ninguno, tambien para quien escribe sin pasar por la API: un origen sin su id, o
     * con el codigo en blanco, lo rechaza el {@code CHECK} de cada tabla.
     */
    @Test
    void aHalfOriginIsRefusedByTheCheckOfBothTables() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Material material = persist(material("ORG-" + suffix, "Half origin material"));
        Warehouse warehouse = persist(warehouse("ORG-" + suffix));
        Project project = persist(project("ORG-" + suffix));
        Reservation reservation = persist(reservation(material, warehouse, project, "1.000000", ReservationStatus.ACTIVE));
        StockMovement movement = persist(movement(material, warehouse, null, StockMovementType.ENTRY, "1.000000", Instant.parse("2026-08-01T10:00:00Z")));
        entityManager.flush();

        for (String half : List.of(
                "update reservation set origin_type = 'MAINTENANCE_ORDER', origin_code = 'MO-000001' where id = :id",
                "update reservation set origin_id = gen_random_uuid() where id = :id",
                "update reservation set origin_type = 'MAINTENANCE_ORDER', origin_id = gen_random_uuid(), origin_code = '  ' where id = :id",
                "update stock_movement set origin_type = 'PRODUCTION_REPORT', origin_id = gen_random_uuid() where id = :id",
                "update stock_movement set origin_code = 'PR-000001' where id = :id")) {
            UUID id = half.contains("update reservation") ? reservation.getId() : movement.getId();
            entityManager.createNativeQuery("savepoint half_origin").executeUpdate();
            PersistenceException refused = assertThrows(PersistenceException.class,
                    () -> entityManager.createNativeQuery(half).setParameter("id", id).executeUpdate(), half);
            assertTrue(String.valueOf(refused.getMessage()).contains("_origin_complete"), refused.getMessage());
            entityManager.createNativeQuery("rollback to savepoint half_origin").executeUpdate();
        }
        assertEquals(1, entityManager.createNativeQuery(
                        "update reservation set origin_type = 'MAINTENANCE_ORDER', origin_id = gen_random_uuid(), origin_code = 'MO-000001' where id = :id")
                .setParameter("id", reservation.getId()).executeUpdate());
    }

    /** El plan de una consulta, entero, en una linea. */
    private String plan(String sql) {
        List<?> lines = entityManager.createNativeQuery("explain " + sql).getResultList();
        return lines.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(" "));
    }

    /**
     * La busqueda por texto de los catalogos: codigo o nombre, sin distinguir mayusculas, y en
     * blanco no filtra nada. Un solo helper para los cinco, asi que se prueban los cinco.
     */
    @Test
    void searchMatchesCodeOrNameCaseInsensitivelyOnEveryCatalogue() {
        Material byCode = persist(material("MAT-ZIRC", "Contact wire"));
        persist(material("MAT-STEEL", "Zirconium bracket"));
        persist(material("MAT-PLAIN", "Insulator"));
        persist(warehouse("WH-ZIRC"));
        persist(warehouse("WH-PLAIN"));
        persist(project("PRJ-ZIRC"));
        persist(project("PRJ-PLAIN"));
        persist(Supplier.builder().code("SUP-001").name("Zirconium Mills").build());
        persist(Supplier.builder().code("SUP-002").name("Plain Steel").build());
        persist(assembly("ASM-ZIRC", byCode));
        flushAndClear();

        assertEquals(2, materialRepository.findAll(MaterialSpecification.codeOrNameContains("zIrC")).size());
        assertEquals(1, warehouseRepository.findAll(WarehouseSpecification.codeOrNameContains("zirc")).size());
        assertEquals(1, projectRepository.findAll(ProjectSpecification.codeOrNameContains("ZIRC")).size());
        assertEquals(1, supplierRepository.findAll(SupplierSpecification.codeOrNameContains("mills")).size());
        assertEquals(1, assemblyRepository.findAll(AssemblySpecification.codeOrNameContains("zirc")).size());
        assertEquals(warehouseRepository.count(), warehouseRepository.findAll(WarehouseSpecification.codeOrNameContains("  ")).size());
        assertEquals(0, projectRepository.findAll(ProjectSpecification.codeOrNameContains("zirc")
                .and(ProjectSpecification.activeEquals(false))).size());
    }

    @Test
    void customQueriesAggregateMovementsAndActiveReservations() {
        Material material = persist(material("MAT-AGG", "Aggregate material"));
        Warehouse warehouse = persist(warehouse("WH-AGG"));
        Project project = persist(project("PRJ-AGG"));
        persist(movement(material, warehouse, project, StockMovementType.ENTRY, "12.000000", Instant.parse("2026-08-01T09:00:00Z")));
        persist(movement(material, warehouse, project, StockMovementType.OUTPUT, "5.000000", Instant.parse("2026-08-01T10:00:00Z")));
        persist(reservation(material, warehouse, project, "2.000000", ReservationStatus.ACTIVE));
        persist(reservation(material, warehouse, project, "4.000000", ReservationStatus.CANCELLED));
        flushAndClear();

        BigDecimal stock = stockMovementRepository.calculateSignedQuantity(
                material.getId(),
                warehouse.getId(),
                null,
                java.util.List.of(StockMovementType.ENTRY, StockMovementType.POSITIVE_ADJUSTMENT, StockMovementType.INCOMING_TRANSFER),
                BigDecimal.ZERO
        );
        BigDecimal reserved = reservationRepository.calculateActiveReservedQuantity(material.getId(), warehouse.getId(), BigDecimal.ZERO);

        assertEquals(0, new BigDecimal("7.000000").compareTo(stock));
        assertEquals(0, new BigDecimal("2.000000").compareTo(reserved));
    }

    @Test
    void lowStockFilterReadsAvailableQuantityFromTheInventoryBalanceProjection() {
        Material lowMaterial = material("MAT-LOW", "Below minimum material");
        lowMaterial.setMinimumStockLevel(new BigDecimal("10.000000"));
        Material stockedMaterial = material("MAT-STOCKED", "Above minimum material");
        stockedMaterial.setMinimumStockLevel(new BigDecimal("10.000000"));
        Material reservedMaterial = material("MAT-RESERVED", "Fully reserved material");
        reservedMaterial.setMinimumStockLevel(new BigDecimal("10.000000"));
        persist(lowMaterial);
        persist(stockedMaterial);
        persist(reservedMaterial);
        Warehouse warehouse = persist(warehouse("WH-LOW"));
        // No stock_movement rows at all: the filter must answer from the projection, and the reserved
        // material must count as low even though its physical quantity is above the minimum.
        persist(balance(lowMaterial, warehouse, "5.000000", "0.000000"));
        persist(balance(stockedMaterial, warehouse, "20.000000", "0.000000"));
        persist(balance(reservedMaterial, warehouse, "20.000000", "15.000000"));
        flushAndClear();

        assertEquals(
                java.util.List.of("MAT-LOW", "MAT-RESERVED"),
                lowStockCodes(MaterialSpecification.stockBelowMinimum(warehouse.getId()))
        );
        assertEquals(
                java.util.List.of("MAT-LOW", "MAT-RESERVED"),
                lowStockCodes(MaterialSpecification.stockBelowMinimum(null))
        );
    }

    @Test
    void relationshipsAndDatabaseConstraintsAreEnforced() {
        Material material = persist(material("MAT-REL", "Relationship material"));
        Warehouse warehouse = persist(warehouse("WH-REL"));
        Project project = persist(project("PRJ-REL"));
        persist(reservation(material, warehouse, project, "1.000000", ReservationStatus.ACTIVE));
        flushAndClear();

        Reservation stored = reservationRepository.findAll(ReservationSpecification.materialIdEquals(material.getId())).getFirst();

        assertEquals("MAT-REL", stored.getMaterial().getCode());
        assertThrows(PersistenceException.class, () -> {
            persist(material("MAT-REL", "Duplicate material"));
            entityManager.flush();
        });
    }

    /**
     * El alta y la modificacion de un paquete de ejecucion son la misma sentencia: la entrega es
     * at-least-once, asi que un alta reentregada tiene que actualizar en vez de reventar por la
     * restriccion unica.
     */
    @Test
    void masterDataUpsertCreatesTheProjectOnceAndUpdatesItAfterwards() {
        assertEquals(1, projectRepository.upsertFromMasterData(
                "mto-configuration", "42", "EP-42", "Tramo Sants-Sagrera", true, 10L));
        entityManager.clear();
        assertEquals(1, projectRepository.upsertFromMasterData(
                "mto-configuration", "42", "EP-42", "Tramo Sants-Sagrera (revisado)", false, 11L));
        entityManager.clear();

        Project project = projectRepository
                .findBySourceServiceAndSourceEntityId("mto-configuration", "42")
                .orElseThrow();
        assertEquals("EP-42", project.getCode());
        assertEquals("Tramo Sants-Sagrera (revisado)", project.getName());
        assertFalse(project.getActive());
        assertTrue(project.isSynchronized());
        assertEquals(1, projectRepository.count());
    }

    /**
     * Los proyectos creados a mano quedan con el origen a NULL, y PostgreSQL considera distintos dos
     * NULL en un indice unico: la restriccion de origen no les afecta por muchos que haya.
     */
    @Test
    void locallyCreatedProjectsAreUnaffectedByTheSourceUniqueConstraint() {
        persist(Project.builder().code("PRJ-001").name("Local one").build());
        persist(Project.builder().code("PRJ-002").name("Local two").build());
        projectRepository.upsertFromMasterData("mto-configuration", "42", "EP-42", "Sincronizado", true, 10L);
        entityManager.flush();
        entityManager.clear();

        assertEquals(3, projectRepository.count());
        assertFalse(projectRepository.findByCode("PRJ-001").orElseThrow().isSynchronized());
    }

    /**
     * La baja desactiva y no borra: reservation y stock_movement apuntan a project con on delete
     * restrict, de modo que un proyecto con historial no se podria borrar aunque se quisiera.
     */
    @Test
    void masterDataDeletionDeactivatesTheProjectAndKeepsItsHistory() {
        projectRepository.upsertFromMasterData("mto-configuration", "42", "EP-42", "Tramo", true, 10L);
        entityManager.clear();

        assertEquals(1, projectRepository.deactivateFromMasterData("mto-configuration", "42", 11L));
        entityManager.clear();

        Project project = projectRepository
                .findBySourceServiceAndSourceEntityId("mto-configuration", "42")
                .orElseThrow();
        assertFalse(project.getActive());
        // Un paquete que este servicio nunca vio no es un error.
        assertEquals(0, projectRepository.deactivateFromMasterData("mto-configuration", "99", 11L));
    }


    /**
     * El escenario que esto arregla: el evento 10 falla y se reprograma, el 11 llega y se aplica, y
     * cuando el 10 se reintenta ya no debe pisar al 11 con el nombre viejo.
     */
    @Test
    void aChangeArrivingBehindWhatWasAlreadyAppliedIsDiscarded() {
        projectRepository.upsertFromMasterData("mto-configuration", "42", "EP-42", "Nombre nuevo", true, 11L);
        entityManager.clear();

        assertEquals(0, projectRepository.upsertFromMasterData(
                "mto-configuration", "42", "EP-42", "Nombre viejo", true, 10L));
        entityManager.clear();

        Project project = projectRepository
                .findBySourceServiceAndSourceEntityId("mto-configuration", "42")
                .orElseThrow();
        assertEquals("Nombre nuevo", project.getName());
        assertEquals(11L, project.getSourceSequenceNumber());
    }

    /**
     * Un UPDATE retrasado detras de un DELETE reactivaba el proyecto. La baja adelanta la marca de
     * agua aunque el proyecto ya estuviera inactivo, que es justo lo que cierra este agujero.
     */
    @Test
    void anUpdateArrivingAfterADeletionDoesNotBringTheProjectBack() {
        projectRepository.upsertFromMasterData("mto-configuration", "42", "EP-42", "Tramo", true, 10L);
        entityManager.clear();
        assertEquals(1, projectRepository.deactivateFromMasterData("mto-configuration", "42", 11L));
        entityManager.clear();

        assertEquals(0, projectRepository.upsertFromMasterData(
                "mto-configuration", "42", "EP-42", "Tramo", true, 10L));
        entityManager.clear();

        assertFalse(projectRepository
                .findBySourceServiceAndSourceEntityId("mto-configuration", "42")
                .orElseThrow()
                .getActive());
    }

    /** Igual numero es el mismo cambio, no uno anterior: se aplica en lugar de descartarse. */
    @Test
    void aChangeWithTheSameSequenceNumberIsStillApplied() {
        projectRepository.upsertFromMasterData("mto-configuration", "42", "EP-42", "Tramo", true, 10L);
        entityManager.clear();

        assertEquals(1, projectRepository.upsertFromMasterData(
                "mto-configuration", "42", "EP-42", "Tramo revisado", true, 10L));
    }

    /**
     * Sin numero no se puede ordenar, asi que se aplica; pero la marca de agua anterior se conserva
     * en lugar de borrarse, o el siguiente evento viejo entraria.
     */
    @Test
    void aChangeWithoutSequenceNumberIsAppliedAndKeepsTheStoredWatermark() {
        projectRepository.upsertFromMasterData("mto-configuration", "42", "EP-42", "Tramo", true, 10L);
        entityManager.clear();

        assertEquals(1, projectRepository.upsertFromMasterData(
                "mto-configuration", "42", "EP-42", "Sin secuencia", true, null));
        entityManager.clear();

        Project project = projectRepository
                .findBySourceServiceAndSourceEntityId("mto-configuration", "42")
                .orElseThrow();
        assertEquals("Sin secuencia", project.getName());
        assertEquals(10L, project.getSourceSequenceNumber());
    }

    /**
     * Una clave se reclama una sola vez por operación y por quien la manda: la de otro cliente o la de
     * otra operación son otras claves. Lo creado se apunta una vez y no se sobrescribe.
     */
    @Test
    void anIdempotencyKeyIsClaimedOncePerOperationAndCaller() {
        UUID reservationId = UUID.randomUUID();

        assertEquals(1, idempotentRequestRepository.claim("RESERVATION", "key-1", "hash-1", "mto-maintenance-svc"));
        assertEquals(0, idempotentRequestRepository.claim("RESERVATION", "key-1", "hash-1", "mto-maintenance-svc"));
        assertEquals(1, idempotentRequestRepository.claim("RESERVATION", "key-1", "hash-1", "warehouse.operator"));
        assertEquals(1, idempotentRequestRepository.claim("OUTPUT", "key-1", "hash-1", "mto-maintenance-svc"));
        assertEquals(1, idempotentRequestRepository.recordResource("RESERVATION", "key-1", "mto-maintenance-svc", reservationId));
        assertEquals(0, idempotentRequestRepository.recordResource("RESERVATION", "key-1", "mto-maintenance-svc", UUID.randomUUID()));
        entityManager.clear();

        IdempotentRequest stored = idempotentRequestRepository
                .findByOperationAndCreatedByAndIdempotencyKey(IdempotentOperation.RESERVATION, "mto-maintenance-svc", "key-1")
                .orElseThrow();
        assertEquals("hash-1", stored.getRequestHash());
        assertEquals(reservationId, stored.getResourceId());
        assertNull(idempotentRequestRepository
                .findByOperationAndCreatedByAndIdempotencyKey(IdempotentOperation.OUTPUT, "mto-maintenance-svc", "key-1")
                .orElseThrow()
                .getResourceId());
    }

    /** La garantía es la restricción, no el {@code on conflict}: una inserción a pelo con la misma clave falla. */
    @Test
    void theIdempotentRequestTableKeepsASingleRowPerKey() {
        idempotentRequestRepository.claim("OUTPUT", "key-1", "hash-1", "mto-maintenance-svc");

        assertThrows(PersistenceException.class, () -> {
            entityManager.createNativeQuery("""
                    insert into idempotent_request (operation, idempotency_key, request_hash, created_by, updated_by)
                    values ('OUTPUT', 'key-1', 'hash-2', 'mto-maintenance-svc', 'mto-maintenance-svc')
                    """).executeUpdate();
            entityManager.flush();
        });
    }

    /**
     * Dos peticiones con la misma clave a la vez, con dos transacciones de verdad. La segunda no ve
     * la fila sin confirmar de la primera, pero espera en el índice único hasta que la primera
     * termina, y entonces no inserta nada y lee lo que la primera creó. Es lo que hace que un
     * reintento que llega mientras la petición original sigue en curso no escriba dos veces.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aSecondClaimOfTheSameKeyWaitsForTheFirstAndThenSeesWhatItCreated() throws Exception {
        String key = "concurrent-" + UUID.randomUUID();
        UUID created = UUID.randomUUID();
        TransactionStatus first = transactionManager.getTransaction(new DefaultTransactionDefinition());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            assertEquals(1, idempotentRequestRepository.claim("OUTPUT", key, "hash-1", "mto-maintenance-svc"));

            Future<Optional<UUID>> second = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                if (idempotentRequestRepository.claim("OUTPUT", key, "hash-1", "mto-maintenance-svc") == 1) {
                    return Optional.<UUID>empty();
                }
                return idempotentRequestRepository
                        .findByOperationAndCreatedByAndIdempotencyKey(IdempotentOperation.OUTPUT, "mto-maintenance-svc", key)
                        .map(IdempotentRequest::getResourceId);
            }));
            Thread.sleep(300);
            assertFalse(second.isDone(), "the second claim must wait while the first transaction is open");

            idempotentRequestRepository.recordResource("OUTPUT", key, "mto-maintenance-svc", created);
            transactionManager.commit(first);

            assertEquals(Optional.of(created), second.get(10, TimeUnit.SECONDS));
        } finally {
            if (!first.isCompleted()) {
                transactionManager.rollback(first);
            }
            executor.shutdownNow();
            deleteIdempotentRequests(key);
        }
    }

    /**
     * Si la escritura falla (stock dijo que no), su transacción revierte y la reclamación se va con
     * ella: el reintento con la misma clave se ejecuta como si fuera el primero.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aClaimRolledBackWithItsWriteLeavesTheKeyFreeForTheRetry() {
        String key = "rolled-back-" + UUID.randomUUID();
        UUID created = UUID.randomUUID();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        try {
            transaction.executeWithoutResult(status -> {
                assertEquals(1, idempotentRequestRepository.claim("RESERVATION", key, "hash-1", "mto-maintenance-svc"));
                status.setRollbackOnly();
            });

            transaction.executeWithoutResult(status -> {
                assertEquals(1, idempotentRequestRepository.claim("RESERVATION", key, "hash-1", "mto-maintenance-svc"));
                assertEquals(1, idempotentRequestRepository.recordResource("RESERVATION", key, "mto-maintenance-svc", created));
            });

            assertEquals(created, transaction.execute(status -> idempotentRequestRepository
                    .findByOperationAndCreatedByAndIdempotencyKey(IdempotentOperation.RESERVATION, "mto-maintenance-svc", key)
                    .orElseThrow()
                    .getResourceId()));
        } finally {
            deleteIdempotentRequests(key);
        }
    }

    /**
     * La V11 escribe la salida que le falta a cada reserva consumida antes de que consumir escribiera
     * el libro, y solo esa: la consumida con una salida de movimientos ya tiene la suya, y la activa y
     * la liberada no salen. Se ejecuta el script de verdad dos veces, porque Flyway lo corrió sobre las
     * tablas vacías al arrancar: la segunda pasada no duplica nada.
     */
    @Test
    void theBackfillWritesTheMissingOutputOfAConsumedReservationOnce() throws Exception {
        Material material = persist(material("MAT-V11", "Contact wire"));
        Warehouse warehouse = persist(warehouse("WH-V11"));
        Project project = persist(project("PRJ-V11"));
        Reservation withoutOutput = persist(reservation(material, warehouse, project, "4.000000", ReservationStatus.CONSUMED));
        Reservation withOutput = persist(reservation(material, warehouse, project, "2.000000", ReservationStatus.CONSUMED));
        StockMovement existing = movement(material, warehouse, project, StockMovementType.OUTPUT, "2.000000",
                Instant.parse("2026-08-01T12:00:00Z"));
        existing.setReservation(withOutput);
        persist(existing);
        Reservation active = persist(reservation(material, warehouse, project, "1.000000", ReservationStatus.ACTIVE));
        Reservation released = persist(reservation(material, warehouse, project, "3.000000", ReservationStatus.RELEASED));
        flushAndClear();
        // Quien la consumió va con SQL y no por la entidad: AuditingEntityListener pisaría updated_by con
        // el actor del test ("system") si un contexto con auditoría arrancó antes en la misma JVM, porque
        // el aspecto @Configurable que lo configura es uno para toda ella.
        entityManager.createNativeQuery("update reservation set updated_by = 'almacen.responsable' where id = :id")
                .setParameter("id", withoutOutput.getId())
                .executeUpdate();
        String backfill = new ClassPathResource("db/migration/V11__backfill_outputs_of_consumed_reservations.sql")
                .getContentAsString(StandardCharsets.UTF_8);

        entityManager.unwrap(Session.class).doWork(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate(backfill);
                statement.executeUpdate(backfill);
            }
        });
        entityManager.clear();

        List<StockMovement> backfilled = outputsOf(withoutOutput);
        assertEquals(1, backfilled.size());
        StockMovement output = backfilled.getFirst();
        assertEquals(0, new BigDecimal("4").compareTo(output.getQuantity()));
        assertEquals(material.getId(), output.getMaterial().getId());
        assertEquals(warehouse.getId(), output.getWarehouse().getId());
        assertEquals(project.getId(), output.getProject().getId());
        assertEquals(Instant.parse("2026-08-01T12:00:00Z"), output.getOccurredAt());
        assertEquals("almacen.responsable", output.getCreatedBy());
        assertTrue(output.getNotes().contains("V11"));
        assertEquals(List.of(existing.getId()), outputsOf(withOutput).stream().map(StockMovement::getId).toList());
        assertTrue(outputsOf(active).isEmpty());
        assertTrue(outputsOf(released).isEmpty());
    }

    private List<StockMovement> outputsOf(Reservation reservation) {
        return entityManager.createQuery("""
                        select m from StockMovement m
                         where m.reservation.id = :reservationId and m.type = :type
                        """, StockMovement.class)
                .setParameter("reservationId", reservation.getId())
                .setParameter("type", StockMovementType.OUTPUT)
                .getResultList();
    }

    private java.util.List<String> lowStockCodes(org.springframework.data.jpa.domain.Specification<Material> specification) {
        return materialRepository.findAll(specification).stream()
                .map(Material::getCode)
                .sorted()
                .toList();
    }

    private <T> T persist(T entity) {
        if (entity instanceof AuditableEntity auditableEntity) {
            audit(auditableEntity);
        }
        entityManager.persist(entity);
        return entity;
    }

    /** Lo que confirmaron los tests con transacciones de verdad no se queda en la base que comparten todas las clases. */
    /**
     * El bloqueo del material es lo que serializa las escrituras de saldo de un mismo material
     * ({@code InventoryBalanceServiceImpl}): mientras una transaccion lo tiene, otra que lo pida no
     * lo consigue. Se comprueba con {@code for update nowait} desde otra transaccion, que falla en
     * vez de esperar, y que vuelve a conseguirse en cuanto la primera termina.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void findByIdForUpdateLocksTheMaterialRowUntilTheTransactionEnds() throws Exception {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        UUID materialId = template.execute(status -> {
            Material material = material("MAT-LOCK-" + UUID.randomUUID().toString().substring(0, 8), "Locked material");
            audit(material);
            entityManager.persist(material);
            return material.getId();
        });
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> holder = executor.submit(() -> template.execute(status -> {
                boolean found = materialRepository.findByIdForUpdate(materialId).isPresent();
                locked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return found;
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS));

            assertThrows(RuntimeException.class, () -> template.executeWithoutResult(status -> lockNoWait(materialId)),
                    "the row is locked while the first transaction is open");

            release.countDown();
            assertTrue(holder.get(10, TimeUnit.SECONDS));
            template.executeWithoutResult(status -> assertEquals(1, lockNoWait(materialId).size()));
        } finally {
            release.countDown();
            executor.shutdownNow();
            template.executeWithoutResult(status -> entityManager
                    .createNativeQuery("delete from material where id = :id").setParameter("id", materialId).executeUpdate());
        }
    }

    private List<?> lockNoWait(UUID materialId) {
        return entityManager.createNativeQuery("select id from material where id = :id for update nowait")
                .setParameter("id", materialId).getResultList();
    }

    private void deleteIdempotentRequests(String key) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> entityManager
                .createNativeQuery("delete from idempotent_request where idempotency_key = :key")
                .setParameter("key", key)
                .executeUpdate());
    }

    private void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }

    private static <T extends AuditableEntity> T audited(T entity) {
        audit(entity);
        return entity;
    }

    private static void audit(AuditableEntity entity) {
        Instant now = Instant.parse("2026-08-01T08:00:00Z");
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setCreatedBy("repository-test");
        entity.setUpdatedBy("repository-test");
    }

    private static Material material(String code, String name) {
        return Material.builder()
                .code(code)
                .name(name)
                .unitOfMeasure("unit")
                .minimumStockLevel(BigDecimal.ZERO)
                .build();
    }

    private static Warehouse warehouse(String code) {
        return Warehouse.builder()
                .code(code)
                .name("Warehouse " + code)
                .build();
    }

    private static Project project(String code) {
        return Project.builder()
                .code(code)
                .name("Project " + code)
                .build();
    }

    private static Assembly assembly(String code, Material material) {
        Assembly assembly = Assembly.builder()
                .code(code)
                .name("Assembly " + code)
                .build();
        AssemblyComponent component = AssemblyComponent.builder()
                .material(material)
                .quantity(new BigDecimal("2.000000"))
                .build();
        audit(component);
        assembly.addComponent(component);
        return assembly;
    }

    private static InventoryBalance balance(Material material,
                                            Warehouse warehouse,
                                            String physicalQuantity,
                                            String reservedQuantity) {
        BigDecimal physical = new BigDecimal(physicalQuantity);
        BigDecimal reserved = new BigDecimal(reservedQuantity);
        return InventoryBalance.builder()
                .material(material)
                .warehouse(warehouse)
                .physicalQuantity(physical)
                .reservedQuantity(reserved)
                .availableQuantity(physical.subtract(reserved))
                .build();
    }

    private static StockMovement movement(Material material,
                                          Warehouse warehouse,
                                          Project project,
                                          StockMovementType type,
                                          String quantity,
                                          Instant occurredAt) {
        return StockMovement.builder()
                .material(material)
                .warehouse(warehouse)
                .project(project)
                .type(type)
                .quantity(new BigDecimal(quantity))
                .occurredAt(occurredAt)
                .build();
    }

    private static Reservation reservation(Material material,
                                           Warehouse warehouse,
                                           Project project,
                                           String quantity,
                                           ReservationStatus status) {
        Reservation reservation = Reservation.builder()
                .material(material)
                .warehouse(warehouse)
                .project(project)
                .quantity(new BigDecimal(quantity))
                .status(status)
                .build();
        if (status != ReservationStatus.ACTIVE) {
            reservation.setReleasedAt(Instant.parse("2026-08-01T12:00:00Z"));
        }
        return reservation;
    }
}