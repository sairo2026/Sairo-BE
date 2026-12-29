package com.sairo.be.domain.office.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "사무소 존재 여부 조회 응답")
public record OfficeLookupResponse(
    @Schema(description = "이미 등록된 사무소의 ID, 없으면 null", nullable = true) Long existingOfficeId,
    @Schema(description = "CHECK_FORMAT이면 흔한 개설등록번호 형식이 아니다. 거절이 아니라 확인 안내다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String licenseNumberNotice) {}
