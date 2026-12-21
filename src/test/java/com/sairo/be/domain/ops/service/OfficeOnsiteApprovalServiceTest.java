package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.office.entity.OfficeEntityType;
import com.sairo.be.domain.office.entity.OfficeRegistration;
import com.sairo.be.domain.office.entity.RegistrationStatus;
import com.sairo.be.domain.office.repository.OfficeRegistrationRepository;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.ApproveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.CheckRequest;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.Checks;
import com.sairo.be.domain.ops.dto.response.OpsRegistrationResponse;
import com.sairo.be.domain.ops.entity.OnsiteTypes;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.ApplicantRow;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.CheckRow;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.DesignationRow;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.NewApproval;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.NewCheck;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class OfficeOnsiteApprovalServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-21T01:00:00Z");
  private static final long RECORDER = 21L;
  private static final long APPROVER = 22L;
  private static final long REGISTRATION_ID = 10L;
  private static final long CHECK_ID = 31L;
  private static final long DESIGNATION_ID = 41L;
  private static final String AUTHORITY = "서울특별시 종로구";
  private static final String LICENSE = "11110-2026-00001";
  private static final String BUSINESS_NUMBER = "1234567890";

  private final List<String> events = new ArrayList<>();
  private final TestClock clock = new TestClock(events);
  private final OfficeRegistrationRepository registrations =
      mock(OfficeRegistrationRepository.class);
  private final OfficeOnsiteRepository onsite = mock(OfficeOnsiteRepository.class);
  private final OperatorAccountRepository accounts = mock(OperatorAccountRepository.class);
  private final OpsAuditLogRepository auditLog = mock(OpsAuditLogRepository.class);
  private final OperatorRegistrationReviewService reviewService =
      mock(OperatorRegistrationReviewService.class);
  private final OfficeOnsiteApprovalService service =
      new OfficeOnsiteApprovalService(
          registrations, onsite, accounts, auditLog, reviewService, clock);

  private static final class TestClock extends Clock {
    private final List<String> events;
    private Instant now = NOW;

    private TestClock(List<String> events) {
      this.events = events;
    }

    private void advanceTo(Instant instant) {
      now = instant;
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      events.add("clock");
      return now;
    }
  }

  private OfficeRegistration registration;
  private final ApplicantRow applicant = new ApplicantRow(7L, "김대표", "010-1234-5678", true);

  @BeforeEach
  void setUp() {
    registration = newRegistration();
    when(accounts.isActiveWithRole(RECORDER, OperatorRole.REVIEW)).thenReturn(true);
    when(accounts.isActiveWithRole(APPROVER, OperatorRole.REVIEW)).thenReturn(true);
    when(registrations.findByIdForUpdate(REGISTRATION_ID))
        .thenAnswer(
            invocation -> {
              events.add("registration");
              return Optional.of(registration);
            });
    when(onsite.lockApplicant(7L))
        .thenAnswer(
            invocation -> {
              events.add("applicant");
              return applicant;
            });
    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenAnswer(
            invocation -> {
              events.add("designation");
              return Optional.of(designation(NOW.plusSeconds(86_400)));
            });
    when(onsite.insertCheck(any())).thenReturn(CHECK_ID);
  }

  private static OfficeRegistration newRegistration() {
    OfficeRegistration value =
        OfficeRegistration.draft(
            new OfficeRegistration.Draft(
                7L,
                OfficeEntityType.INDIVIDUAL,
                AUTHORITY,
                LICENSE,
                BUSINESS_NUMBER,
                "테스트공인중개사",
                "김대표",
                "010-1234-5678",
                "서울 종로구 1",
                "REPRESENTATIVE"));
    ReflectionTestUtils.setField(value, "id", REGISTRATION_ID);
    ReflectionTestUtils.setField(value, "createdAt", NOW.minusSeconds(7 * 86_400));
    return value;
  }

  private static DesignationRow designation(Instant expiresAt) {
    return new DesignationRow(
        DESIGNATION_ID,
        REGISTRATION_ID,
        AUTHORITY,
        LICENSE,
        BUSINESS_NUMBER,
        "DIRECT_VISIT",
        "직접 방문",
        OnsiteTypes.DesignationStatus.APPROVED,
        APPROVER,
        "승인자",
        NOW.minusSeconds(86_400),
        RECORDER,
        "기록자",
        NOW.minusSeconds(3600),
        expiresAt,
        null,
        null,
        null);
  }

  private static DesignationRow designationWith(
      long id, String businessNumber, OnsiteTypes.DesignationStatus status) {
    return new DesignationRow(
        id,
        REGISTRATION_ID,
        AUTHORITY,
        LICENSE,
        businessNumber,
        "DIRECT_VISIT",
        "직접 방문",
        status,
        APPROVER,
        "승인자",
        NOW.minusSeconds(86_400),
        RECORDER,
        "기록자",
        NOW.minusSeconds(3600),
        NOW.plusSeconds(86_400),
        null,
        null,
        null);
  }

  private CheckRow check(OnsiteTypes.Outcome outcome, Instant recordedAt, String digest) {
    return new CheckRow(
        CHECK_ID,
        REGISTRATION_ID,
        DESIGNATION_ID,
        7L,
        outcome,
        "ONSITE_VISIT",
        "OTHER_OFFICIAL",
        "MATCHED",
        recordedAt.minusSeconds(60),
        "OPERATING",
        true,
        true,
        true,
        true,
        "공식 확인",
        "현장 확인",
        null,
        digest,
        RECORDER,
        "기록자",
        recordedAt);
  }

  private String currentDigest() {
    return OnsiteApprovalRules.factsDigest(OnsiteApprovalRules.facts(registration, applicant));
  }

  private CheckRequest checkRequest(OnsiteTypes.Decision decision) {
    return new CheckRequest(
        decision,
        OnsiteTypes.SourceType.OTHER_OFFICIAL,
        OnsiteTypes.LookupResult.MATCHED,
        OffsetDateTime.ofInstant(NOW.minusSeconds(300), ZoneOffset.UTC),
        OnsiteTypes.BusinessStatus.OPERATING,
        new Checks(true, true, true, true),
        "김대표",
        "010-1234-5678",
        "공식 사이트에서 직접 확인",
        "현장에서 신분증과 대표 권한 확인",
        null);
  }

  private ApproveRequest approveRequest() {
    return new ApproveRequest(
        OnsiteTypes.Basis.ONSITE_VISIT,
        CHECK_ID,
        new Checks(true, true, true, true),
        "공식 확인",
        null);
  }

  private void readyCheck(Instant recordedAt) {
    when(onsite.latestCheck(REGISTRATION_ID))
        .thenReturn(Optional.of(check(OnsiteTypes.Outcome.READY, recordedAt, currentDigest())));
  }

  private static ErrorCode codeOf(Runnable action) {
    try {
      action.run();
    } catch (BusinessException e) {
      return e.getErrorCode();
    }
    return null;
  }

  private ErrorCode recordCode(OnsiteTypes.Decision decision) {
    return codeOf(() -> service.recordCheck(RECORDER, REGISTRATION_ID, checkRequest(decision)));
  }

  private ErrorCode approveCode(long operatorId) {
    return codeOf(() -> service.approveOnsite(operatorId, REGISTRATION_ID, approveRequest()));
  }

  @Test
  void 심사_역할이_없는_운영자는_현장_확인을_기록할_수_없다() {
    when(accounts.isActiveWithRole(RECORDER, OperatorRole.REVIEW)).thenReturn(false);

    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.FORBIDDEN);
    verify(onsite, never()).insertCheck(any());
  }

  @Test
  void 승인된_지정이_없는_신청은_현장_확인을_기록할_수_없다() {
    when(onsite.lockOpenDesignation(REGISTRATION_ID)).thenReturn(Optional.empty());

    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.FORBIDDEN);
    verify(onsite, never()).insertCheck(any());
  }

  @Test
  void 제안만_된_지정이나_만료된_지정은_쓸_수_없다() {
    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenReturn(
            Optional.of(
                designationWith(
                    DESIGNATION_ID, BUSINESS_NUMBER, OnsiteTypes.DesignationStatus.PROPOSED)));
    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.FORBIDDEN);

    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenReturn(Optional.of(designation(NOW.minusSeconds(1))));
    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.FORBIDDEN);
    verify(onsite, never()).insertCheck(any());
  }

  @Test
  void 지정의_사업자번호가_신청과_다르면_기록할_수_없다() {
    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenReturn(
            Optional.of(
                designationWith(
                    DESIGNATION_ID, "9999999999", OnsiteTypes.DesignationStatus.APPROVED)));

    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.FORBIDDEN);
  }

  @Test
  void 이미_승인됐거나_일반_증빙으로_전환된_신청은_기록할_수_없다() {
    ReflectionTestUtils.setField(registration, "status", RegistrationStatus.APPROVED);
    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.INVALID_TRANSITION);

    ReflectionTestUtils.setField(registration, "status", RegistrationStatus.DRAFT);
    when(onsite.hasSwitchedToEvidence(REGISTRATION_ID)).thenReturn(true);
    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.INVALID_TRANSITION);
    verify(onsite, never()).insertCheck(any());
  }

  @Test
  void 신청자_계정이_활성이_아니면_진행_기록을_남길_수_없다() {
    when(onsite.lockApplicant(7L)).thenReturn(new ApplicantRow(7L, "김대표", "010-1234-5678", false));

    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.INVALID_TRANSITION);
    verify(onsite, never()).insertCheck(any());
  }

  @Test
  void 진행_조건이_어긋난_기록은_저장하지_않는다() {
    CheckRequest weak =
        new CheckRequest(
            OnsiteTypes.Decision.PROCEED,
            OnsiteTypes.SourceType.OTHER_OFFICIAL,
            OnsiteTypes.LookupResult.MATCHED,
            OffsetDateTime.ofInstant(NOW.minusSeconds(300), ZoneOffset.UTC),
            OnsiteTypes.BusinessStatus.OPERATING,
            new Checks(true, true, false, true),
            "김대표",
            "010-1234-5678",
            "공식 확인",
            "현장 확인",
            null);

    assertThatThrownBy(() -> service.recordCheck(RECORDER, REGISTRATION_ID, weak))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
              assertThat(e.getFieldErrors())
                  .extracting(f -> f.field())
                  .containsExactly("checks.representativeAuthorityVerified");
            });
    verify(onsite, never()).insertCheck(any());
    verify(auditLog, never()).insert(anyLong(), anyString(), anyString(), any(), any(), any());
  }

  @Test
  void 개인정보처럼_보이는_숫자가_든_메모는_저장하지_않는다() {
    CheckRequest leaking =
        new CheckRequest(
            OnsiteTypes.Decision.PROCEED,
            OnsiteTypes.SourceType.OTHER_OFFICIAL,
            OnsiteTypes.LookupResult.MATCHED,
            OffsetDateTime.ofInstant(NOW.minusSeconds(300), ZoneOffset.UTC),
            OnsiteTypes.BusinessStatus.OPERATING,
            new Checks(true, true, true, true),
            "김대표",
            "010-1234-5678",
            "공식 확인",
            "주민번호 900101-1234567 확인",
            null);

    assertThat(codeOf(() -> service.recordCheck(RECORDER, REGISTRATION_ID, leaking)))
        .isEqualTo(ErrorCode.INVALID_REQUEST);
    verify(onsite, never()).insertCheck(any());
  }

  @Test
  void 공식_조회가_안_된_보류는_ON_HOLD로_남고_승인_가능_기록이_되지_않는다() {
    CheckRequest hold =
        new CheckRequest(
            OnsiteTypes.Decision.HOLD,
            OnsiteTypes.SourceType.SEOUL_REAL_ESTATE_PORTAL,
            OnsiteTypes.LookupResult.NOT_REFLECTED,
            OffsetDateTime.ofInstant(NOW.minusSeconds(300), ZoneOffset.UTC),
            OnsiteTypes.BusinessStatus.UNKNOWN,
            new Checks(false, false, false, false),
            null,
            null,
            "공식 사이트에 아직 반영되지 않음",
            "정부 데이터 반영 대기",
            null);
    when(onsite.findCheck(CHECK_ID))
        .thenReturn(Optional.of(check(OnsiteTypes.Outcome.ON_HOLD, NOW, currentDigest())));

    service.recordCheck(RECORDER, REGISTRATION_ID, hold);

    ArgumentCaptor<NewCheck> saved = ArgumentCaptor.forClass(NewCheck.class);
    verify(onsite).insertCheck(saved.capture());
    assertThat(saved.getValue().outcome()).isEqualTo(OnsiteTypes.Outcome.ON_HOLD);
    assertThat(saved.getValue().recordedByOperatorId()).isEqualTo(RECORDER);
    assertThat(saved.getValue().recordedAt()).isEqualTo(NOW);
  }

  @Test
  void 일반_증빙_심사로_전환하면_종결_기록이_남는다() {
    CheckRequest switching =
        new CheckRequest(
            OnsiteTypes.Decision.SWITCH_TO_EVIDENCE,
            OnsiteTypes.SourceType.OTHER_OFFICIAL,
            OnsiteTypes.LookupResult.MISMATCH,
            OffsetDateTime.ofInstant(NOW.minusSeconds(300), ZoneOffset.UTC),
            OnsiteTypes.BusinessStatus.UNKNOWN,
            new Checks(false, false, false, false),
            null,
            null,
            "공식 자료와 신청서가 다름",
            "대표 권한 확인 불가",
            null);
    when(onsite.findCheck(CHECK_ID))
        .thenReturn(
            Optional.of(check(OnsiteTypes.Outcome.SWITCHED_TO_EVIDENCE, NOW, currentDigest())));

    service.recordCheck(RECORDER, REGISTRATION_ID, switching);

    ArgumentCaptor<NewCheck> saved = ArgumentCaptor.forClass(NewCheck.class);
    verify(onsite).insertCheck(saved.capture());
    assertThat(saved.getValue().outcome()).isEqualTo(OnsiteTypes.Outcome.SWITCHED_TO_EVIDENCE);
  }

  @Test
  void 모든_조건이_맞는_진행은_READY로_남고_감사_기록과_요약이_저장된다() {
    when(onsite.findCheck(CHECK_ID))
        .thenReturn(Optional.of(check(OnsiteTypes.Outcome.READY, NOW, currentDigest())));

    service.recordCheck(RECORDER, REGISTRATION_ID, checkRequest(OnsiteTypes.Decision.PROCEED));

    ArgumentCaptor<NewCheck> saved = ArgumentCaptor.forClass(NewCheck.class);
    verify(onsite).insertCheck(saved.capture());
    assertThat(saved.getValue().outcome()).isEqualTo(OnsiteTypes.Outcome.READY);
    assertThat(saved.getValue().designationId()).isEqualTo(DESIGNATION_ID);
    assertThat(saved.getValue().factsDigest()).isEqualTo(currentDigest());
    verify(auditLog)
        .insert(
            eq(RECORDER),
            eq("OFFICE_REGISTRATION_ONSITE_CHECK_RECORDED"),
            eq("OFFICE_REGISTRATION"),
            eq(REGISTRATION_ID),
            anyString(),
            eq(NOW));
  }

  @Test
  void 기록자가_자기_기록을_승인할_수_없다() {
    readyCheck(NOW.minusSeconds(600));

    assertThat(approveCode(RECORDER)).isEqualTo(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 심사_역할이_없는_운영자는_승인할_수_없다() {
    readyCheck(NOW.minusSeconds(600));
    when(accounts.isActiveWithRole(APPROVER, OperatorRole.REVIEW)).thenReturn(false);

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.FORBIDDEN);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 승인할_수_없는_상태의_신청은_승인할_수_없다() {
    readyCheck(NOW.minusSeconds(600));
    for (RegistrationStatus status :
        new RegistrationStatus[] {
          RegistrationStatus.APPROVED,
          RegistrationStatus.REJECTED,
          RegistrationStatus.REVOKED,
          RegistrationStatus.CANCELLED
        }) {
      ReflectionTestUtils.setField(registration, "status", status);
      assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.INVALID_TRANSITION);
    }
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 승인자가_다시_확인하지_않은_항목이_있으면_승인할_수_없다() {
    readyCheck(NOW.minusSeconds(600));
    ApproveRequest unchecked =
        new ApproveRequest(
            OnsiteTypes.Basis.ONSITE_VISIT,
            CHECK_ID,
            new Checks(true, true, false, true),
            "공식 확인",
            null);

    assertThat(codeOf(() -> service.approveOnsite(APPROVER, REGISTRATION_ID, unchecked)))
        .isEqualTo(ErrorCode.INVALID_REQUEST);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 기록이_없거나_최신_기록이_아니거나_다른_신청의_기록이면_승인할_수_없다() {
    when(onsite.latestCheck(REGISTRATION_ID)).thenReturn(Optional.empty());
    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.INVALID_TRANSITION);

    readyCheck(NOW.minusSeconds(600));
    ApproveRequest otherCheck =
        new ApproveRequest(
            OnsiteTypes.Basis.ONSITE_VISIT,
            CHECK_ID + 1,
            new Checks(true, true, true, true),
            "공식 확인",
            null);
    assertThat(codeOf(() -> service.approveOnsite(APPROVER, REGISTRATION_ID, otherCheck)))
        .isEqualTo(ErrorCode.INVALID_TRANSITION);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void READY가_아닌_기록으로는_승인할_수_없다() {
    for (OnsiteTypes.Outcome outcome :
        new OnsiteTypes.Outcome[] {
          OnsiteTypes.Outcome.ON_HOLD, OnsiteTypes.Outcome.SWITCHED_TO_EVIDENCE
        }) {
      when(onsite.latestCheck(REGISTRATION_ID))
          .thenReturn(Optional.of(check(outcome, NOW.minusSeconds(600), currentDigest())));
      assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.INVALID_TRANSITION);
    }
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 기록자가_비활성이거나_심사_역할을_잃으면_승인이_무효가_된다() {
    readyCheck(NOW.minusSeconds(600));
    when(accounts.isActiveWithRole(RECORDER, OperatorRole.REVIEW)).thenReturn(false);

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.APPROVAL_INVALIDATED);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 기록이_72시간을_넘으면_승인이_무효가_된다() {
    readyCheck(NOW.minusSeconds(72 * 3600 + 1));

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.APPROVAL_INVALIDATED);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 신청자_계정이_활성이_아니면_승인할_수_없다() {
    readyCheck(NOW.minusSeconds(600));
    when(onsite.lockApplicant(7L)).thenReturn(new ApplicantRow(7L, "김대표", "010-1234-5678", false));

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.INVALID_TRANSITION);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 지정이_회수됐거나_만료됐으면_승인할_수_없다() {
    readyCheck(NOW.minusSeconds(600));
    when(onsite.lockOpenDesignation(REGISTRATION_ID)).thenReturn(Optional.empty());
    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.FORBIDDEN);

    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenReturn(Optional.of(designation(NOW.minusSeconds(1))));
    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.FORBIDDEN);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 기록한_뒤_지정이_다른_지정으로_바뀌었으면_승인이_무효가_된다() {
    readyCheck(NOW.minusSeconds(600));
    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenReturn(
            Optional.of(
                designationWith(
                    DESIGNATION_ID + 1, BUSINESS_NUMBER, OnsiteTypes.DesignationStatus.APPROVED)));

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.APPROVAL_INVALIDATED);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 기록_뒤_신청_사실이_바뀌었으면_승인이_무효가_된다() {
    readyCheck(NOW.minusSeconds(600));
    ReflectionTestUtils.setField(registration, "requestedRepresentativeName", "박다른");

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.APPROVAL_INVALIDATED);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 모든_조건이_맞으면_공용_승인_뒤_승인_기록과_지정_소진을_남긴다() {
    readyCheck(NOW.minusSeconds(600));
    ReflectionTestUtils.setField(registration, "resultingOfficeId", 99L);
    OpsRegistrationResponse expected =
        new OpsRegistrationResponse(REGISTRATION_ID, "APPROVED", 99L, 1, null, null, 1L);
    when(reviewService.finalizeApproval(any())).thenReturn(expected);

    OpsRegistrationResponse actual =
        service.approveOnsite(APPROVER, REGISTRATION_ID, approveRequest());

    assertThat(actual).isSameAs(expected);
    ArgumentCaptor<OperatorRegistrationReviewService.Approval> approval =
        ArgumentCaptor.forClass(OperatorRegistrationReviewService.Approval.class);
    verify(reviewService).finalizeApproval(approval.capture());
    assertThat(approval.getValue().onsite()).isTrue();
    assertThat(approval.getValue().operatorId()).isEqualTo(APPROVER);
    assertThat(approval.getValue().auditAction()).isEqualTo("OFFICE_REGISTRATION_ONSITE_APPROVED");
    assertThat(approval.getValue().from()).isEqualTo(RegistrationStatus.DRAFT);
    assertThat(approval.getValue().firstApplicationFallback())
        .isEqualTo(registration.getCreatedAt());
    ArgumentCaptor<NewApproval> saved = ArgumentCaptor.forClass(NewApproval.class);
    verify(onsite).insertApproval(saved.capture());
    assertThat(saved.getValue().approvedByOperatorId()).isEqualTo(APPROVER);
    assertThat(saved.getValue().recordedByOperatorId()).isEqualTo(RECORDER);
    assertThat(saved.getValue().officeId()).isEqualTo(99L);
    verify(onsite).consumeDesignation(DESIGNATION_ID, REGISTRATION_ID, NOW);
  }

  @Test
  void 공용_승인이_실패하면_승인_기록과_지정_소진을_남기지_않는다() {
    readyCheck(NOW.minusSeconds(600));
    when(reviewService.finalizeApproval(any()))
        .thenThrow(new BusinessException(ErrorCode.OFFICE_ALREADY_EXISTS));

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.OFFICE_ALREADY_EXISTS);
    verify(onsite, never()).insertApproval(any());
    verify(onsite, never()).consumeDesignation(anyLong(), anyLong(), any());
  }

  @Test
  void 존재하지_않는_신청은_찾을_수_없다() {
    when(registrations.findByIdForUpdate(999L)).thenReturn(Optional.empty());

    assertThat(codeOf(() -> service.approveOnsite(APPROVER, 999L, approveRequest())))
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 기록은_신청_신청자_지정_순서로_잠근_뒤에_시각을_읽는다() {
    when(onsite.findCheck(CHECK_ID))
        .thenReturn(Optional.of(check(OnsiteTypes.Outcome.READY, NOW, currentDigest())));

    service.recordCheck(RECORDER, REGISTRATION_ID, checkRequest(OnsiteTypes.Decision.PROCEED));

    assertThat(events).startsWith("registration", "applicant", "designation", "clock");
    assertThat(events.subList(0, 3)).doesNotContain("clock");
  }

  @Test
  void 승인은_신청_신청자_지정_순서로_잠근_뒤에_시각을_읽는다() {
    readyCheck(NOW.minusSeconds(600));
    when(reviewService.finalizeApproval(any()))
        .thenReturn(
            new OpsRegistrationResponse(REGISTRATION_ID, "APPROVED", 99L, 1, null, null, 1L));
    ReflectionTestUtils.setField(registration, "resultingOfficeId", 99L);

    service.approveOnsite(APPROVER, REGISTRATION_ID, approveRequest());

    assertThat(events).startsWith("registration", "applicant", "designation", "clock");
    assertThat(events.subList(0, 3)).doesNotContain("clock");
  }

  @Test
  void 지정_잠금을_기다리는_동안_지정이_만료되면_기록할_수_없다() {
    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenAnswer(
            invocation -> {
              events.add("designation");
              clock.advanceTo(NOW.plusSeconds(120));
              return Optional.of(designation(NOW.plusSeconds(60)));
            });

    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.FORBIDDEN);
    verify(onsite, never()).insertCheck(any());
  }

  @Test
  void 지정_잠금을_기다리는_동안_지정이_만료되면_승인할_수_없다() {
    readyCheck(NOW.minusSeconds(600));
    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenAnswer(
            invocation -> {
              events.add("designation");
              clock.advanceTo(NOW.plusSeconds(120));
              return Optional.of(designation(NOW.plusSeconds(60)));
            });

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.FORBIDDEN);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 지정_잠금을_기다리는_동안_72시간이_지나면_승인이_무효가_된다() {
    readyCheck(NOW.minusSeconds(72 * 3600 - 30));
    when(onsite.lockOpenDesignation(REGISTRATION_ID))
        .thenAnswer(
            invocation -> {
              events.add("designation");
              clock.advanceTo(NOW.plusSeconds(60));
              return Optional.of(designation(NOW.plusSeconds(86_400)));
            });

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.APPROVAL_INVALIDATED);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 지정을_기다리는_사이_다른_승인이_지정을_소진하거나_회수하면_기록도_승인도_거부된다() {
    readyCheck(NOW.minusSeconds(600));
    when(onsite.lockOpenDesignation(REGISTRATION_ID)).thenReturn(Optional.empty());

    assertThat(recordCode(OnsiteTypes.Decision.PROCEED)).isEqualTo(ErrorCode.FORBIDDEN);
    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.FORBIDDEN);
    verify(onsite, never()).insertCheck(any());
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 연락처_변경이_먼저_커밋돼_잠금한_최신_계정과_기록이_다르면_승인이_무효가_된다() {
    readyCheck(NOW.minusSeconds(600));
    when(onsite.lockApplicant(7L)).thenReturn(new ApplicantRow(7L, "김대표", "010-9999-0000", true));

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.APPROVAL_INVALIDATED);
    verify(reviewService, never()).finalizeApproval(any());
    verify(onsite, never()).insertApproval(any());
  }

  @Test
  void 잠금한_최신_계정이_비활성이면_승인할_수_없다() {
    readyCheck(NOW.minusSeconds(600));
    when(onsite.lockApplicant(7L)).thenReturn(new ApplicantRow(7L, "김대표", "010-1234-5678", false));

    assertThat(approveCode(APPROVER)).isEqualTo(ErrorCode.INVALID_TRANSITION);
    verify(reviewService, never()).finalizeApproval(any());
  }

  @Test
  void 승인_기록은_공용_승인_다음에_남기고_지정_소진은_그_다음이다() {
    readyCheck(NOW.minusSeconds(600));
    ReflectionTestUtils.setField(registration, "resultingOfficeId", 99L);
    when(reviewService.finalizeApproval(any()))
        .thenReturn(
            new OpsRegistrationResponse(REGISTRATION_ID, "APPROVED", 99L, 1, null, null, 1L));

    service.approveOnsite(APPROVER, REGISTRATION_ID, approveRequest());

    var order = org.mockito.Mockito.inOrder(reviewService, onsite);
    order.verify(reviewService).finalizeApproval(any());
    order.verify(onsite).insertApproval(any());
    order.verify(onsite).consumeDesignation(DESIGNATION_ID, REGISTRATION_ID, NOW);
  }

  @Test
  void 소진이_실패하면_예외를_그대로_올려_같은_트랜잭션이_되돌아간다() {
    readyCheck(NOW.minusSeconds(600));
    ReflectionTestUtils.setField(registration, "resultingOfficeId", 99L);
    when(reviewService.finalizeApproval(any()))
        .thenReturn(
            new OpsRegistrationResponse(REGISTRATION_ID, "APPROVED", 99L, 1, null, null, 1L));
    org.mockito.Mockito.doThrow(new IllegalStateException("소진 실패"))
        .when(onsite)
        .consumeDesignation(anyLong(), anyLong(), any());

    assertThatThrownBy(() -> service.approveOnsite(APPROVER, REGISTRATION_ID, approveRequest()))
        .isInstanceOf(IllegalStateException.class);
  }
}
