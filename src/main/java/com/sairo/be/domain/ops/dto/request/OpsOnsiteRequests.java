package com.sairo.be.domain.ops.dto.request;

import com.sairo.be.domain.ops.entity.OnsiteTypes;
import com.sairo.be.global.support.PlainText;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;

public final class OpsOnsiteRequests {

  private OpsOnsiteRequests() {}

  @Schema(description = "운영자가 확인한 항목. 모두 직접 확인한 뒤에만 참으로 보낸다")
  public record Checks(
      @Schema(description = "개설등록번호 확인") boolean licenseNumberVerified,
      @Schema(description = "사업자 영업 상태 확인") boolean businessStatusVerified,
      @Schema(description = "신청자의 실제 대표 권한 확인. 공식 조회 성공으로 대신하지 않는다")
          boolean representativeAuthorityVerified,
      @Schema(description = "신청자 본인 확인") boolean identityVerified) {

    public boolean allVerified() {
      return licenseNumberVerified
          && businessStatusVerified
          && representativeAuthorityVerified
          && identityVerified;
    }
  }

  @Schema(description = "현장 확인 대상 지정 제안")
  public record DesignationProposeRequest(
      @Schema(description = "지정 대상 신청 ID. 이 신청만 지정을 쓸 수 있다") @NotNull Long registrationId,
      @Schema(description = "등록관청", example = "서울특별시 종로구") @NotBlank @PlainText(max = 100)
          String registrationAuthority,
      @Schema(description = "개설등록번호", example = "11110-2026-00001") @NotBlank @PlainText(max = 30)
          String realEstateLicenseNumber,
      @Schema(description = "사업자등록번호 10자리(하이픈 허용)", example = "123-45-67890")
          @NotBlank @PlainText(max = 12)
          String businessRegistrationNumber,
      @Schema(description = "지정 사유. 개인정보를 적지 않는다") @NotBlank @PlainText(max = 300)
          String reasonNote) {}

  @Schema(description = "현장 확인 대상 지정 회수")
  public record DesignationRevokeRequest(
      @Schema(description = "회수 사유") @NotBlank @PlainText(max = 300) String reason) {}

  @Schema(description = "현장 확인 기록. 기록은 고칠 수 없고 새 기록만 더할 수 있다")
  public record CheckRequest(
      @Schema(description = "PROCEED는 승인 가능 기록, HOLD는 보류, SWITCH_TO_EVIDENCE는 일반 증빙 심사 전환") @NotNull OnsiteTypes.Decision decision,
      @Schema(description = "운영자가 본 공식 자료 종류") @NotNull OnsiteTypes.SourceType officialSourceType,
      @Schema(description = "공식 자료 확인 결과. 자동 조회가 아니라 운영자 수기 확인이다") @NotNull OnsiteTypes.LookupResult officialLookupResult,
      @Schema(description = "공식 자료를 본 시각") @NotNull OffsetDateTime officialCheckedAt,
      @Schema(description = "공식 자료상 영업 상태") @NotNull OnsiteTypes.BusinessStatus businessStatus,
      @Schema(description = "운영자 확인 항목") @NotNull @Valid Checks checks,
      @Schema(description = "대면 확인한 신청자 이름. PROCEED이면 필수") @PlainText(min = 0, max = 50)
          String applicantName,
      @Schema(description = "대면 확인한 신청자 연락처. PROCEED이면 필수") @PlainText(min = 0, max = 30)
          String applicantPhone,
      @Schema(description = "공식 자료 확인 근거. 개인정보 원문을 적지 않는다") @NotBlank @PlainText(max = 500)
          String officialSourceNote,
      @Schema(description = "현장 확인 내용") @NotBlank @PlainText(max = 1000) String fieldCheckNote,
      @Schema(description = "메모") @PlainText(min = 0, max = 500) String memo) {}

  @Schema(description = "현장 확인 기반 승인 요청")
  public record ApproveRequest(
      @Schema(description = "승인 근거. ONSITE_VISIT만 허용") @NotNull OnsiteTypes.Basis basis,
      @Schema(description = "승인자가 확인한 현장 확인 기록 ID. 가장 최근 기록이어야 한다") @NotNull Long onsiteCheckId,
      @Schema(description = "승인자가 다시 확인한 항목. 모두 참이어야 한다") @NotNull @Valid Checks checks,
      @Schema(description = "공식 자료 확인 근거") @NotBlank @PlainText(max = 500)
          String officialSourceNote,
      @Schema(description = "메모") @PlainText(min = 0, max = 500) String memo) {}
}
