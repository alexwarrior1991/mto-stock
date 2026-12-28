package com.alejandro.mtostock.application.mapper;

import com.alejandro.mtostock.application.dto.origin.OriginRequest;
import com.alejandro.mtostock.application.dto.origin.OriginResponse;
import com.alejandro.mtostock.infrastructure.persistence.entity.Origin;
import org.mapstruct.Mapper;

/**
 * Maps the origin of a reservation or a movement between its request, its embedded columns and its response.
 */
@Mapper(config = MapStructCentralConfig.class)
public interface OriginMapper {

    Origin toEntity(OriginRequest request);

    OriginResponse toResponse(Origin origin);
}
