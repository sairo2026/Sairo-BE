package com.sairo.be.domain.contract.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

public record ContractSliceCriteria(
    String contractStatus,
    String propertyAddress,
    String partyName,
    Boolean includeExcluded,
    Integer leaseEndWithinDays,
    @Schema(description = "담당자 한 명") Long managingMembershipId,
    @Schema(description = "체결일 시작. 그날을 포함한다", example = "2026-12-01") String signedFrom,
    @Schema(description = "체결일 끝. 그날을 포함한다", example = "2026-12-31") String signedTo,
    @Schema(description = "잔금 예정일 시작. 그날을 포함한다") String balanceDueFrom,
    @Schema(description = "잔금 예정일 끝. 그날을 포함한다") String balanceDueTo,
    @Schema(description = "createdAt, signedDate, balanceDueDate 뒤에 ,asc 또는 ,desc") String sort) {

  @Override
  public String toString() {
    return "ContractSliceCriteria[redacted]";
  }
}
