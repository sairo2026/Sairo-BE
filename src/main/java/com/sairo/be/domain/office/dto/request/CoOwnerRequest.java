package com.sairo.be.domain.office.dto.request;

import com.sairo.be.global.port.CoOwnerAuthority.Permission;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.Set;

@Schema(description = "공동 대표 지정 또는 권한 변경 요청")
public record CoOwnerRequest(
    @Schema(description = "STAFF 구성원 관리, CONSENT 재위탁 동의 관리") @NotEmpty
        Set<@NotNull Permission> permissions) {}
