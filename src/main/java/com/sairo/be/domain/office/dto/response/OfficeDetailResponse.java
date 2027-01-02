package com.sairo.be.domain.office.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "사무소 기본정보")
public record OfficeDetailResponse(
    Long officeId,
    String name,
    String entityType,
    String registrationAuthority,
    @Schema(description = "중개보조원에게는 null", nullable = true) String realEstateLicenseNumber,
    @Schema(description = "중개보조원에게는 null", nullable = true) String businessRegistrationNumber,
    String representativeName,
    @Schema(description = "중개보조원에게는 null", nullable = true) String representativePhone,
    String address,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    boolean internalTest,
    @Schema(description = "고객에게 보이는 업무 연락처. 정하지 않았으면 null", nullable = true)
        String businessContactPhone,
    @Schema(description = "지금 고객 화면에 나가는 연락처. 중개보조원에게는 대표 연락처를 주지 않는다", nullable = true)
        String customerContactPhone,
    @Schema(description = "고객에게 나가는 연락처의 출처. BUSINESS, REPRESENTATIVE, NONE 중 하나")
        String customerContactSource,
    @Schema(description = "업무 연락처를 지우면 고객에게 보일 연락처. 중개보조원에게는 대표 연락처를 주지 않는다", nullable = true)
        String contactPhoneWithoutBusiness,
    @Schema(description = "업무 연락처를 지웠을 때 고객에게 나갈 연락처의 출처. REPRESENTATIVE, NONE 중 하나")
        String contactSourceWithoutBusiness) {}
