package com.sairo.be.domain.office.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.legal.service.LegalNoticeService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.OfficeCoOwnerRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository;
import com.sairo.be.domain.office.repository.OwnerTransferRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ContractAssignments;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MemberDevicePurge;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.port.OwnerTransferHooks;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.OfficeMembershipLock;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.InOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

class OfficeMembershipLockOrderTest {

  private static final long OFFICE = 10L;
  private static final long TARGET = 31L;
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), ZoneOffset.UTC);

  private final MembershipRecordRepository repository = mock(MembershipRecordRepository.class);
  private final OfficeMembershipHistoryRepository history =
      mock(OfficeMembershipHistoryRepository.class);
  private final MemberSessionRefreshService sessions = mock(MemberSessionRefreshService.class);
  private final StepUpState stepUp = mock(StepUpState.class);
  private final AdvisoryLock advisoryLock = mock(AdvisoryLock.class);
  private final OfficeMembershipLock officeLock = mock(OfficeMembershipLock.class);
  private final MemberWorkHandoverService handover = mock(MemberWorkHandoverService.class);
  private final DeputyQuotaService quota = mock(DeputyQuotaService.class);
  private final NotificationPublisher publisher = mock(NotificationPublisher.class);
  private final JdbcClient jdbcClient = mock(JdbcClient.class, Answers.RETURNS_DEEP_STUBS);
  private final HttpSession session = mock(HttpSession.class);
  private final StaffPrincipal owner = new StaffPrincipal(1L, 20L, OFFICE, "대표", StaffRole.OWNER);

  @BeforeEach
  void approvedOwner() {
    MembershipRecordRepository.Row row = mock(MembershipRecordRepository.Row.class);
    when(row.userId()).thenReturn(owner.userId());
    when(row.officeId()).thenReturn(OFFICE);
    when(row.role()).thenReturn(OfficeMembershipRole.OWNER);
    when(row.status()).thenReturn(OfficeMembershipStatus.APPROVED);
    when(repository.find(owner.membershipId())).thenReturn(Optional.of(row));
  }

  @Test
  void 대표_이전으로_권한이_사라진_요청은_소속_잠금_뒤_거절한다() {
    when(repository.find(owner.membershipId())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> adminService().suspend(owner, TARGET, "사유", 1L))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));

    InOrder order = inOrder(officeLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(repository).find(owner.membershipId());
    verify(repository, never()).lock(TARGET);
    verifyNoInteractions(handover, sessions, history);
  }

  @Test
  void 소속_버전이_달라졌으면_정지와_복귀와_회수를_실행하지_않는다() {
    MembershipRecordRepository.Row changed = mock(MembershipRecordRepository.Row.class);
    when(changed.officeId()).thenReturn(OFFICE);
    when(changed.version()).thenReturn(2L);
    when(repository.lock(TARGET)).thenReturn(Optional.of(changed));
    var service = adminService();
    assertVersionConflict(() -> service.suspend(owner, TARGET, "사유", 1L));
    assertVersionConflict(() -> service.reinstate(owner, TARGET, 1L));
    assertVersionConflict(() -> service.revoke(owner, session, TARGET, "사유", 1L));
    verifyNoInteractions(handover, sessions, history);
  }

  private void assertVersionConflict(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.VERSION_CONFLICT));
  }

  private MembershipAdminService adminService() {
    return new MembershipAdminService(
        repository,
        history,
        sessions,
        stepUp,
        advisoryLock,
        officeLock,
        handover,
        quota,
        publisher,
        mock(MemberDevicePurge.class),
        new InvitationPrivacy(false),
        jdbcClient,
        CLOCK,
        new CoOwnerAccess(mock(OfficeCoOwnerRepository.class), false));
  }

  @Test
  void 역할_변경은_사무소_락을_구성원_행보다_먼저_잡는다() {
    when(repository.lock(TARGET)).thenReturn(Optional.empty());
    catchThrowable(
        () ->
            adminService()
                .changeRole(owner, session, TARGET, 1L, OfficeMembershipRole.AGENT, null, null));
    InOrder order = inOrder(officeLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(repository).lock(TARGET);
  }

  @Test
  void 정지는_사무소_락을_구성원_행보다_먼저_잡는다() {
    when(repository.lock(TARGET)).thenReturn(Optional.empty());
    catchThrowable(() -> adminService().suspend(owner, TARGET, "사유", null));
    InOrder order = inOrder(officeLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(repository).lock(TARGET);
  }

  @Test
  void 정지_해제는_사무소_락을_구성원_행보다_먼저_잡는다() {
    when(repository.lock(TARGET)).thenReturn(Optional.empty());
    catchThrowable(() -> adminService().reinstate(owner, TARGET, null));
    InOrder order = inOrder(officeLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(repository).lock(TARGET);
  }

  @Test
  void 소속_회수는_사무소_락을_구성원_행보다_먼저_잡는다() {
    when(repository.lock(TARGET)).thenReturn(Optional.empty());
    catchThrowable(() -> adminService().revoke(owner, session, TARGET, "사유", null));
    InOrder order = inOrder(officeLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(repository).lock(TARGET);
  }

  @Test
  void 나가기는_사무소_락을_구성원_행보다_먼저_잡는다() {
    when(repository.lock(anyLong())).thenReturn(Optional.empty());
    catchThrowable(() -> adminService().leave(owner));
    InOrder order = inOrder(officeLock, advisoryLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(advisoryLock).lockForTransaction("office-owner:" + OFFICE);
    order.verify(repository).lock(20L);
  }

  @Test
  void 참여_승인은_사무소_락을_정원_락과_구성원_행보다_먼저_잡는다() {
    MembershipDecisionService service =
        new MembershipDecisionService(
            repository,
            history,
            quota,
            sessions,
            jdbcClient,
            advisoryLock,
            officeLock,
            mock(LegalNoticeService.class),
            mock(MailSender.class),
            publisher,
            mock(com.sairo.be.global.support.AccountLock.class),
            CLOCK,
            mock(ContractAssignments.class),
            handover,
            mock(OfficeWriteRestriction.class),
            mock(InternalTestOfficeMembers.class),
            new InvitationPrivacy(false),
            new CoOwnerAccess(mock(OfficeCoOwnerRepository.class), false),
            "http://localhost",
            false);
    when(repository.lock(TARGET)).thenReturn(Optional.empty());
    catchThrowable(() -> service.approve(owner, TARGET));
    InOrder order = inOrder(officeLock, advisoryLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(advisoryLock).lockForTransaction("membership-quota:" + OFFICE);
    order.verify(repository).lock(TARGET);
  }

  @Test
  void 대표_이전_요청은_사무소_락을_먼저_잡는다() {
    OwnerTransferService service =
        new OwnerTransferService(
            mock(OwnerTransferRepository.class),
            repository,
            sessions,
            stepUp,
            advisoryLock,
            officeLock,
            jdbcClient,
            publisher,
            mock(OwnerTransferHooks.class),
            CLOCK,
            new CoOwnerAccess(mock(OfficeCoOwnerRepository.class), false));
    catchThrowable(
        () ->
            service.create(
                owner,
                session,
                new com.sairo.be.domain.office.dto.request.OwnerTransferCreateRequest(99L)));
    InOrder order = inOrder(officeLock, advisoryLock);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(advisoryLock).lockForTransaction("owner-transfer:" + OFFICE);
  }

  @Test
  void 대표_이전_완료는_이전_행을_잠그기_전에_사무소_락을_잡는다() {
    OwnerTransferRepository transfers = mock(OwnerTransferRepository.class);
    OwnerTransferRepository.Row row =
        new OwnerTransferRepository.Row(
            5L, OFFICE, 20L, 21L, "UNDER_REVIEW", null, null, null, null, null, null, null);
    when(transfers.find(5L)).thenReturn(Optional.of(row));
    when(transfers.lock(5L)).thenReturn(Optional.empty());
    OwnerTransferService service =
        new OwnerTransferService(
            transfers,
            repository,
            sessions,
            stepUp,
            advisoryLock,
            officeLock,
            jdbcClient,
            publisher,
            mock(OwnerTransferHooks.class),
            CLOCK,
            new CoOwnerAccess(mock(OfficeCoOwnerRepository.class), false));
    catchThrowable(() -> service.complete(5L));
    InOrder order = inOrder(officeLock, advisoryLock, transfers);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(advisoryLock).lockForTransaction("owner-transfer:" + OFFICE);
    order.verify(transfers).lock(5L);
  }

  @Test
  void 사무소_종료의_대표_확인은_사무소_락을_먼저_잡는다() {
    OfficeClosureMembershipService service =
        new OfficeClosureMembershipService(
            jdbcClient,
            advisoryLock,
            officeLock,
            sessions,
            new CoOwnerAccess(mock(OfficeCoOwnerRepository.class), false));
    catchThrowable(() -> service.lockAndCheckOwner(OFFICE, 20L));
    InOrder order = inOrder(officeLock, advisoryLock);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(advisoryLock).lockAllForTransaction(org.mockito.ArgumentMatchers.anyCollection());
  }

  @Test
  void 초대는_사무소_락을_가장_먼저_잡고_호출자를_다시_확인한_뒤_사용자_락을_잡는다() {
    MembershipDecisionService service =
        new MembershipDecisionService(
            repository,
            history,
            quota,
            sessions,
            jdbcClient,
            advisoryLock,
            officeLock,
            mock(LegalNoticeService.class),
            mock(MailSender.class),
            publisher,
            mock(com.sairo.be.global.support.AccountLock.class),
            CLOCK,
            mock(ContractAssignments.class),
            handover,
            mock(OfficeWriteRestriction.class),
            mock(InternalTestOfficeMembers.class),
            new InvitationPrivacy(false),
            new CoOwnerAccess(mock(OfficeCoOwnerRepository.class), false),
            "http://localhost",
            false);
    catchThrowable(
        () ->
            service.invite(
                owner,
                new com.sairo.be.domain.office.dto.request.MembershipInviteRequest(
                    "a@example.com", null)));
    InOrder order = inOrder(officeLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(repository).find(20L);
    org.mockito.Mockito.verify(advisoryLock, org.mockito.Mockito.never())
        .lockForTransaction(org.mockito.ArgumentMatchers.startsWith("membership:user:"));
  }

  @Test
  void 재신청은_사무소_락을_거절된_소속_행보다_먼저_잡는다() {
    MembershipApplicationService service =
        new MembershipApplicationService(
            repository,
            history,
            jdbcClient,
            advisoryLock,
            officeLock,
            mock(LegalNoticeService.class),
            publisher,
            mock(com.sairo.be.global.support.RequestRateLimiter.class),
            mock(InternalTestOfficeMembers.class),
            mock(com.sairo.be.global.support.AccountLock.class),
            CLOCK);
    MembershipRecordRepository.Row row = mock(MembershipRecordRepository.Row.class);
    when(row.officeId()).thenReturn(OFFICE);
    when(row.userId()).thenReturn(7L);
    when(repository.find(TARGET)).thenReturn(Optional.of(row));
    when(repository.lock(TARGET)).thenReturn(Optional.empty());
    catchThrowable(() -> service.startReapplication(7L, TARGET, null));
    InOrder order = inOrder(officeLock, repository);
    order.verify(officeLock).lockExclusive(OFFICE);
    order.verify(repository).lock(TARGET);
  }
}
