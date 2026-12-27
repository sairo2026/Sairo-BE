package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.legal.service.DeletionQueueService;
import com.sairo.be.domain.legal.service.KakaoUnlinkEventService;
import com.sairo.be.domain.legal.service.WithdrawalRetentionService;
import com.sairo.be.domain.office.service.OfficeWithdrawalService;
import com.sairo.be.global.security.SessionTerminator;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class WithdrawalLockOrderTest {

  private static final long USER = 7L;

  private final AppUserRepository users = mock(AppUserRepository.class);
  private final OfficeWithdrawalService offices = mock(OfficeWithdrawalService.class);
  private final AdvisoryLock advisoryLock = mock(AdvisoryLock.class);
  private final WithdrawalService service =
      new WithdrawalService(
          users,
          offices,
          mock(WithdrawalRetentionService.class),
          mock(DeletionQueueService.class),
          mock(KakaoUnlinkEventService.class),
          mock(SessionTerminator.class),
          mock(StepUpState.class),
          advisoryLock,
          Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), ZoneOffset.UTC));

  @Test
  void 탈퇴는_사용자_락_다음_사무소_락을_잡고_대표_여부를_그_뒤에_확인한다() {
    catchThrowable(() -> service.withdraw(USER, mock(HttpSession.class)));
    InOrder order = inOrder(advisoryLock, offices, users);
    order.verify(advisoryLock).lockForTransaction("password-reset:" + USER);
    order.verify(offices).lockMembershipOffices(USER);
    order.verify(users).findForUpdate(USER);
    verify(offices, never())
        .releaseForWithdrawal(
            org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any());
  }
}
