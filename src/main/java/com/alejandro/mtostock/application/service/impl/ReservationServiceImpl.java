package com.alejandro.mtostock.application.service.impl;

import com.alejandro.mtostock.application.dto.audit.EntityRevisionResponse;
import com.alejandro.mtostock.application.dto.common.PageResponse;
import com.alejandro.mtostock.application.dto.reservation.ReservationRequest;
import com.alejandro.mtostock.application.dto.reservation.ReservationResponse;
import com.alejandro.mtostock.application.dto.reservation.ReservationUpdateRequest;
import com.alejandro.mtostock.application.exception.NotFoundException;
import com.alejandro.mtostock.application.mapper.ReservationMapper;
import com.alejandro.mtostock.application.service.EntityAuditService;
import com.alejandro.mtostock.application.service.IdempotentRequestService;
import com.alejandro.mtostock.application.service.ReservationEngine;
import com.alejandro.mtostock.application.service.ReservationService;
import com.alejandro.mtostock.application.service.StockMovementService;
import com.alejandro.mtostock.infrastructure.persistence.entity.EntityReferenceFactory;
import com.alejandro.mtostock.infrastructure.persistence.entity.IdempotentOperation;
import com.alejandro.mtostock.infrastructure.persistence.entity.Reservation;
import com.alejandro.mtostock.infrastructure.persistence.entity.ReservationStatus;
import com.alejandro.mtostock.infrastructure.persistence.repository.ReservationRepository;
import com.alejandro.mtostock.infrastructure.persistence.specification.ReservationSpecification;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates reservation use cases through the dedicated reservation engine.
 */
@Service
@RequiredArgsConstructor
class ReservationServiceImpl implements ReservationService {

    private final ReservationRepository reservationRepository;
    private final ReservationMapper reservationMapper;
    private final EntityAuditService entityAuditService;
    private final ReservationEngine reservationEngine;
    private final EntityReferenceFactory entityReferenceFactory;
    private final IdempotentRequestService idempotentRequestService;
    private final StockMovementService stockMovementService;

    @Override
    @Transactional
    public ReservationResponse create(ReservationRequest request, String idempotencyKey) {
        Optional<UUID> applied = idempotentRequestService.claim(IdempotentOperation.RESERVATION, idempotencyKey, request);
        if (applied.isPresent()) {
            return findById(applied.get());
        }
        Reservation reservation = reservationMapper.toEntity(request);
        reservation.setReservedAt(request.reservedAt() == null ? Instant.now() : request.reservedAt());
        Reservation created = reservationEngine.create(reservation);
        idempotentRequestService.complete(IdempotentOperation.RESERVATION, idempotencyKey, created.getId());
        return reservationMapper.toResponse(created);
    }

    @Override
    @Transactional
    public ReservationResponse update(UUID id, ReservationUpdateRequest request) {
        // Bloqueada desde la primera lectura, como en el motor: el material del que se parte es el de la reserva tal como queda.
        Reservation currentReservation = reservationRepository.findByIdForUpdate(id).orElseThrow(() -> new NotFoundException("Reservation", id));
        Reservation requestedReservation = Reservation.builder()
                .material(currentReservation.getMaterial())
                .warehouse(entityReferenceFactory.toWarehouse(request.warehouseId()))
                .project(entityReferenceFactory.toProject(request.projectId()))
                .quantity(request.quantity())
                .build();
        return reservationMapper.toResponse(reservationEngine.update(id, requestedReservation));
    }

    @Override
    @Transactional
    public ReservationResponse cancel(UUID id) {
        return reservationMapper.toResponse(reservationEngine.cancel(id));
    }

    @Override
    @Transactional
    public ReservationResponse release(UUID id) {
        return reservationMapper.toResponse(reservationEngine.release(id));
    }

    /**
     * Consumir es una salida del libro: sin ella el físico bajaba y el libro no lo contaba. Se devuelve
     * la reserva, ya consumida, como siempre.
     */
    @Override
    @Transactional
    public ReservationResponse consume(UUID id) {
        stockMovementService.registerReservationConsumption(id);
        return findById(id);
    }

    @Override
    @Transactional(readOnly = true)
    public ReservationResponse findById(UUID id) {
        return reservationMapper.toResponse(reservationRepository.findById(id).orElseThrow(() -> new NotFoundException("Reservation", id)));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<ReservationResponse> search(UUID warehouseId, ReservationStatus status, UUID projectId, UUID materialId,
                                                    String originCode, Pageable pageable) {
        Specification<Reservation> specification = Specification.where(ReservationSpecification.warehouseIdEquals(warehouseId))
                .and(ReservationSpecification.statusEquals(status))
                .and(ReservationSpecification.projectIdEquals(projectId))
                .and(ReservationSpecification.materialIdEquals(materialId))
                .and(ReservationSpecification.originCodeEquals(originCode));
        return reservationMapper.toPageResponse(reservationRepository.findAll(specification, pageable));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<EntityRevisionResponse<ReservationResponse>> findRevisions(UUID id, Pageable pageable) {
        return entityAuditService.findRevisions(
                Reservation.class,
                id,
                reservationMapper::toResponse,
                pageable);
    }
}
