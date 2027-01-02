package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

public record VisitCoordinationListResponse(
    Map<String, Long> statusCounts,
    List<Item> items,
    int page,
    int size,
    long totalElements,
    Long filteredCustomerId,
    boolean deferredCustomerEnabled,
    boolean directRecordEnabled) {

  public record Item(
      Long coordinationId,
      @Schema(nullable = true) Long customerId,
      String customerName,
      int candidatePropertyCount,
      String managerName,
      LocalDate periodStartDate,
      LocalDate periodEndDate,
      List<Candidate> candidateProperties,
      String status,
      Long managerMembershipId,
      OffsetDateTime createdAt,
      Long officeId,
      OffsetDateTime updatedAt,
      Long version,
      @Schema(description = "조율 없이 직원이 직접 기록한 방문이다.") boolean directlyRecorded) {}

  public record Candidate(Long candidatePropertyId, String propertyName) {}
}
