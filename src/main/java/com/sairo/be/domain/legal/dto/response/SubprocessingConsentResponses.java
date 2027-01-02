package com.sairo.be.domain.legal.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class SubprocessingConsentResponses {

  private SubprocessingConsentResponses() {}

  @Schema(description = "동의가 기준으로 삼는 처리위탁 안내와 수탁사 목록. 화면에는 이 본문만 표시한다")
  public record Current(
      String noticeVersion,
      String noticeBody,
      OffsetDateTime noticeEffectiveAt,
      String providerListVersion,
      String providerListBody,
      OffsetDateTime providerListEffectiveAt) {}

  @Schema(description = "체크 항목 문구와 승인 상태. INTERNAL_CONFIRMED는 내부 확정이며 외부 법률 검토 완료가 아니다")
  public record Copy(String version, String status) {}

  @Schema(description = "목적별 동의 상태")
  public record PurposeState(
      String purposeCode,
      @Schema(description = "REQUIRED 필수, OPTIONAL 선택") String requirement,
      String label,
      @Schema(
              description =
                  "NOT_CONSENTED, CONSENTED, WITHDRAWN, RECONSENT_REQUIRED(동의했지만 요구 버전이 바뀜)")
          String state,
      @Schema(description = "지금 이 동의로 기능을 쓸 수 있는지. CONSENTED이고 동의 접수가 열려 있을 때만 true")
          boolean effective,
      String consentedNoticeVersion,
      String consentedProviderListVersion,
      OffsetDateTime recordedAt,
      @Schema(description = "기록한 대표의 표시 이름. 대표가 아닌 구성원에게는 null", nullable = true)
          String recordedByName) {}

  public record Status(
      @Schema(description = "기능 플래그. false면 화면을 숨긴다") boolean enabled,
      @Schema(description = "enabled이고 동의 기준 문서가 모두 게시돼 동의를 받을 수 있는 상태") boolean open,
      @Schema(description = "고객 이메일 인증 발송 서버 게이트 적용 여부") boolean customerEmailGateEnforced,
      @Schema(description = "이행 기간 종료일(서울 기준 날짜). 설정이 없거나 출시 가드가 켜진 운영 구성에서는 null", nullable = true)
          java.time.LocalDate graceEndsOn,
      @Schema(description = "이행 기간 중인지. 출시 가드가 켜진 운영 구성에서는 항상 false이며 필수 동의가 없으면 이행 기간과 무관하게 제한된다")
          boolean graceActive,
      @Schema(description = "이행 기간 종료 뒤 재위탁 동의 제한에 적용하는 정책") String postGracePolicy,
      @Schema(description = "지금 이 사무소의 고객 개인정보 신규 저장이 재위탁 동의 부족으로 막혀 있는지") boolean restricted,
      @Schema(description = "신규 승인 사무소에 제한을 적용하는 시행일(서울 기준 날짜). 설정이 없으면 null", nullable = true)
          java.time.LocalDate effectiveOn,
      @Schema(description = "호출자가 동의·철회할 수 있는 대표인지") boolean canManage,
      @Schema(nullable = true) Current current,
      Copy copy,
      List<PurposeState> purposes,
      @Schema(description = "재위탁 동의 제한 중에도 이용 가능한 업무 코드") List<String> allowedTasks) {}

  public record Change(
      @Schema(description = "이번 요청으로 새 기록이 생겼는지. 이미 같은 상태면 false") boolean changed,
      Status status) {}

  public record EventItem(
      Long id,
      String purposeCode,
      String requirementType,
      @Schema(description = "CONSENT 또는 WITHDRAWAL") String eventType,
      String noticeVersion,
      String providerListVersion,
      String copyVersion,
      String recordedByName,
      OffsetDateTime recordedAt) {}

  public record Events(List<EventItem> items) {}

  @Schema(description = "가져오기 화면의 사무소 단위 권한 안내. 저장 시에는 서버가 다시 검사한다.")
  public record ConsentAccess(
      boolean enabled, boolean open, boolean restricted, boolean canManage) {
    public static ConsentAccess of(Status status) {
      return new ConsentAccess(
          status.enabled(), status.open(), status.restricted(), status.canManage());
    }
  }

  @Schema(description = "동의 화면용. 실제 적용 문서와 목적별 상태를 제공한다.")
  public record ConsentDisplay(
      boolean enabled,
      boolean open,
      boolean customerEmailGateEnforced,
      boolean restricted,
      List<String> allowedTasks,
      boolean canManage,
      @Schema(nullable = true) Current current,
      Copy copy,
      List<PurposeState> purposes) {
    public static ConsentDisplay of(Status status) {
      return new ConsentDisplay(
          status.enabled(),
          status.open(),
          status.customerEmailGateEnforced(),
          status.restricted(),
          status.allowedTasks(),
          status.canManage(),
          status.current(),
          status.copy(),
          status.purposes());
    }
  }

  public record ConsentDisplayChange(boolean changed, ConsentDisplay status) {
    public static ConsentDisplayChange of(Change change) {
      return new ConsentDisplayChange(change.changed(), ConsentDisplay.of(change.status()));
    }
  }

  public record ConsentHistoryItem(
      String requirementType,
      String eventType,
      String noticeVersion,
      String providerListVersion,
      String copyVersion,
      @Schema(nullable = true) String recordedByName,
      OffsetDateTime recordedAt) {}

  @Schema(description = "대표 전용 표시 이력. 내부 원장 번호·소속 번호는 포함하지 않는다.")
  public record ConsentHistory(List<ConsentHistoryItem> items) {
    public static ConsentHistory of(Events events) {
      return new ConsentHistory(
          events.items().stream()
              .map(
                  e ->
                      new ConsentHistoryItem(
                          e.requirementType(),
                          e.eventType(),
                          e.noticeVersion(),
                          e.providerListVersion(),
                          e.copyVersion(),
                          e.recordedByName(),
                          e.recordedAt()))
              .toList());
    }
  }
}
