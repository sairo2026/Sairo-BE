package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.DesignationProposeRequest;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.DesignationRevokeRequest;
import com.sairo.be.domain.ops.entity.OnsiteTypes.DesignationStatus;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.DesignationRow;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OfficeOnsiteDesignationServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-21T01:00:00Z");
  private static final long PROPOSER = 21L;
  private static final long APPROVER = 22L;
  private static final long DESIGNATION_ID = 41L;

  private final OfficeOnsiteRepository onsite = mock(OfficeOnsiteRepository.class);
  private final OperatorAccountRepository accounts = mock(OperatorAccountRepository.class);
  private final OpsAuditLogRepository auditLog = mock(OpsAuditLogRepository.class);
  private final OfficeOnsiteDesignationService service =
      new OfficeOnsiteDesignationService(
          onsite, accounts, auditLog, Clock.fixed(NOW, ZoneOffset.UTC));

  @BeforeEach
  void setUp() {
    when(accounts.isActiveWithRole(PROPOSER, OperatorRole.REVIEW)).thenReturn(true);
    when(accounts.isActiveWithRole(APPROVER, OperatorRole.REVIEW)).thenReturn(true);
  }

  private static DesignationRow row(DesignationStatus status) {
    return new DesignationRow(
        DESIGNATION_ID,
        "서울특별시 종로구",
        "11110-2026-00001",
        "1234567890",
        "DIRECT_VISIT",
        "직접 방문",
        status,
        PROPOSER,
        "제안자",
        NOW.minusSeconds(3600),
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private static DesignationProposeRequest proposal(String reason) {
    return new DesignationProposeRequest("서울특별시 종로구", "11110-2026-00001", "123-45-67890", reason);
  }

  private static ErrorCode codeOf(Runnable action) {
    try {
      action.run();
    } catch (BusinessException e) {
      return e.getErrorCode();
    }
    return null;
  }

  @Test
  void 심사_역할이_없으면_지정을_제안할_수_없다() {
    when(accounts.isActiveWithRole(PROPOSER, OperatorRole.REVIEW)).thenReturn(false);

    assertThat(codeOf(() -> service.propose(PROPOSER, proposal("직접 방문 고객"))))
        .isEqualTo(ErrorCode.FORBIDDEN);
    verify(onsite, never()).insertDesignation(any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void 이미_사무소가_있는_대상은_지정할_수_없다() {
    when(onsite.officeExists("11110-2026-00001", "1234567890")).thenReturn(true);

    assertThat(codeOf(() -> service.propose(PROPOSER, proposal("직접 방문 고객"))))
        .isEqualTo(ErrorCode.OFFICE_ALREADY_EXISTS);
    verify(onsite, never()).insertDesignation(any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void 같은_대상의_열린_지정이_있으면_중복_지정할_수_없다() {
    when(onsite.insertDesignation(any(), any(), any(), any(), anyLong(), any()))
        .thenReturn(Optional.empty());

    assertThat(codeOf(() -> service.propose(PROPOSER, proposal("직접 방문 고객"))))
        .isEqualTo(ErrorCode.INVALID_TRANSITION);
    verify(auditLog, never()).insert(anyLong(), anyString(), anyString(), any(), any(), any());
  }

  @Test
  void 사유에_개인정보_숫자가_있으면_지정할_수_없다() {
    assertThat(codeOf(() -> service.propose(PROPOSER, proposal("대표 900101-1234567"))))
        .isEqualTo(ErrorCode.INVALID_REQUEST);
    verify(onsite, never()).insertDesignation(any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void 사업자번호는_하이픈을_뗀_숫자로_저장하고_감사_기록을_남긴다() {
    when(onsite.insertDesignation(any(), any(), any(), any(), anyLong(), any()))
        .thenReturn(Optional.of(DESIGNATION_ID));
    when(onsite.findDesignation(DESIGNATION_ID))
        .thenReturn(Optional.of(row(DesignationStatus.PROPOSED)));

    service.propose(PROPOSER, proposal("직접 방문 고객"));

    verify(onsite)
        .insertDesignation(
            eq("서울특별시 종로구"),
            eq("11110-2026-00001"),
            eq("1234567890"),
            eq("직접 방문 고객"),
            eq(PROPOSER),
            eq(NOW));
    verify(auditLog)
        .insert(
            eq(PROPOSER),
            eq("OFFICE_ONSITE_DESIGNATION_PROPOSED"),
            eq("OFFICE_ONSITE_DESIGNATION"),
            eq(DESIGNATION_ID),
            any(),
            eq(NOW));
  }

  @Test
  void 제안자는_자기_지정을_승인할_수_없다() {
    when(onsite.lockDesignation(DESIGNATION_ID))
        .thenReturn(Optional.of(row(DesignationStatus.PROPOSED)));

    assertThat(codeOf(() -> service.approve(PROPOSER, DESIGNATION_ID)))
        .isEqualTo(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    verify(onsite, never()).approveDesignation(anyLong(), anyLong(), any(), any());
  }

  @Test
  void 제안자가_비활성이면_지정_승인이_무효가_된다() {
    when(onsite.lockDesignation(DESIGNATION_ID))
        .thenReturn(Optional.of(row(DesignationStatus.PROPOSED)));
    when(accounts.isActiveWithRole(PROPOSER, OperatorRole.REVIEW)).thenReturn(false);

    assertThat(codeOf(() -> service.approve(APPROVER, DESIGNATION_ID)))
        .isEqualTo(ErrorCode.APPROVAL_INVALIDATED);
  }

  @Test
  void 제안_상태가_아닌_지정은_승인할_수_없다() {
    for (DesignationStatus status :
        new DesignationStatus[] {
          DesignationStatus.APPROVED, DesignationStatus.CONSUMED, DesignationStatus.REVOKED
        }) {
      when(onsite.lockDesignation(DESIGNATION_ID)).thenReturn(Optional.of(row(status)));
      assertThat(codeOf(() -> service.approve(APPROVER, DESIGNATION_ID)))
          .isEqualTo(ErrorCode.INVALID_TRANSITION);
    }
    verify(onsite, never()).approveDesignation(anyLong(), anyLong(), any(), any());
  }

  @Test
  void 다른_운영자가_승인하면_30일_뒤_만료로_승인된다() {
    when(onsite.lockDesignation(DESIGNATION_ID))
        .thenReturn(Optional.of(row(DesignationStatus.PROPOSED)));
    when(onsite.findDesignation(DESIGNATION_ID))
        .thenReturn(Optional.of(row(DesignationStatus.APPROVED)));

    service.approve(APPROVER, DESIGNATION_ID);

    verify(onsite).approveDesignation(DESIGNATION_ID, APPROVER, NOW, NOW.plusSeconds(30L * 86_400));
    verify(auditLog)
        .insert(
            eq(APPROVER),
            eq("OFFICE_ONSITE_DESIGNATION_APPROVED"),
            eq("OFFICE_ONSITE_DESIGNATION"),
            eq(DESIGNATION_ID),
            any(),
            eq(NOW));
  }

  @Test
  void 이미_쓰였거나_회수된_지정은_회수할_수_없다() {
    for (DesignationStatus status :
        new DesignationStatus[] {DesignationStatus.CONSUMED, DesignationStatus.REVOKED}) {
      when(onsite.lockDesignation(DESIGNATION_ID)).thenReturn(Optional.of(row(status)));
      assertThat(
              codeOf(
                  () ->
                      service.revoke(
                          APPROVER, DESIGNATION_ID, new DesignationRevokeRequest("잘못 지정"))))
          .isEqualTo(ErrorCode.INVALID_TRANSITION);
    }
    verify(onsite, never()).revokeDesignation(anyLong(), anyLong(), any(), any());
  }

  @Test
  void 승인된_지정은_사유와_함께_회수된다() {
    when(onsite.lockDesignation(DESIGNATION_ID))
        .thenReturn(Optional.of(row(DesignationStatus.APPROVED)));
    when(onsite.findDesignation(DESIGNATION_ID))
        .thenReturn(Optional.of(row(DesignationStatus.REVOKED)));

    service.revoke(APPROVER, DESIGNATION_ID, new DesignationRevokeRequest(" 잘못 지정 "));

    verify(onsite).revokeDesignation(DESIGNATION_ID, APPROVER, "잘못 지정", NOW);
    verify(auditLog)
        .insert(
            eq(APPROVER),
            eq("OFFICE_ONSITE_DESIGNATION_REVOKED"),
            eq("OFFICE_ONSITE_DESIGNATION"),
            eq(DESIGNATION_ID),
            any(),
            eq(NOW));
  }

  @Test
  void 존재하지_않는_지정은_찾을_수_없다() {
    when(onsite.lockDesignation(999L)).thenReturn(Optional.empty());

    assertThat(codeOf(() -> service.approve(APPROVER, 999L)))
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
  }
}
