package com.sairo.be.domain.legal.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "법적 고지 확인 기록 결과")
public record LegalNoticeConfirmationResponse(
    @Schema(description = "경로 코드") String routeCode,
    @Schema(description = "확인 항목 코드") String itemCode,
    @Schema(description = "확인한 문구 버전") String version,
    @Schema(description = "확인한 문구의 내용 해시") String contentHash,
    @Schema(description = "묶인 사무소 ID", nullable = true) Long officeId,
    @Schema(
            description = "INITIAL은 해당 경로의 첫 확인, RECONFIRM은 문구 버전이 바뀐 뒤의 다시 확인",
            allowableValues = {"INITIAL", "RECONFIRM"})
        String confirmationKind,
    @Schema(description = "확인 시각") OffsetDateTime confirmedAt,
    @Schema(description = "같은 버전을 이미 확인해 새 기록을 만들지 않고 기존 기록을 돌려준 경우 true")
        boolean alreadyConfirmed) {}
