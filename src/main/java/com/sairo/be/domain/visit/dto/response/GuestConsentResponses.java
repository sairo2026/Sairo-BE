package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class GuestConsentResponses {

  private GuestConsentResponses() {}

  @Schema(description = "고객에게 보여 줄 체크 항목 문구. INTERNAL_CONFIRMED는 내부 확정이며 외부 법률 검토 완료가 아니다")
  public record Copy(String version, String status, String text, String sha256) {}

  @Schema(description = "목적별 동의 상태. 비회원 기능은 모두 선택 동의이며 동의하지 않아도 방문 조율 기본 기능은 쓴다")
  public record PurposeState(
      String purposeCode,
      @Schema(description = "항상 OPTIONAL") String requirement,
      @Schema(
              description =
                  "NOT_CONSENTED, CONSENTED, WITHDRAWN, RECONSENT_REQUIRED(동의했지만 문구나 수탁사 목록 버전이"
                      + " 바뀜)")
          String state,
      @Schema(description = "지금 이 동의로 기능을 쓸 수 있는지. CONSENTED일 때만 true") boolean effective,
      Copy copy,
      @Schema(description = "동의 기준 수탁사 목록 버전. 외부 공급자 처리가 없으면 null", nullable = true)
          String providerListVersion,
      @Schema(description = "OFFICE_CUSTOMER_EMAIL_ONLY 또는 NONE") String providerScope,
      @Schema(description = "마지막 동의 또는 철회 기록 시각", nullable = true) OffsetDateTime recordedAt,
      @Schema(description = "이 목적으로 저장된 활성 자료가 있는지. 동의 기록이 없는 기존 저장분도 true이며 이 화면에서 철회할 수 있다")
          boolean hasStoredData) {}

  public record Status(
      @Schema(description = "기능 플래그. false면 동의 화면을 숨긴다") boolean enabled,
      @Schema(description = "이메일 인증번호 발송 서버 게이트 적용 여부") boolean customerEmailGateEnforced,
      @Schema(description = "동의·철회 요청에 보내야 하는 현재 링크 개인정보 안내 버전") String noticeVersion,
      List<PurposeState> purposes) {}

  public record Change(boolean changed, Status status) {}
}
