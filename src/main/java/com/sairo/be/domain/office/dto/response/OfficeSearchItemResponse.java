package com.sairo.be.domain.office.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "참여할 사무소 검색·자동완성 결과 항목. 사업자등록번호, 대표 이름, 연락처, 상세 주소는 담지 않는다.")
public record OfficeSearchItemResponse(
    Long officeId,
    String name,
    String entityType,
    @Schema(description = "주소에서 시·도와 시·군·구까지만 뽑은 지역", example = "서울특별시 강남구") String regionLabel,
    String registrationAuthority,
    @Schema(description = "뒤 4자리만 남기고 가린 개설등록번호", example = "*****-****-*0123")
        String licenseNumberMasked) {}
