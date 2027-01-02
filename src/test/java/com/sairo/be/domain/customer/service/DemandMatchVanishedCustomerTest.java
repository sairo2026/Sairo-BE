package com.sairo.be.domain.customer.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.customer.entity.Customer;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.CustomerReadRepository.ConditionRow;
import com.sairo.be.domain.customer.repository.CustomerRepository;
import com.sairo.be.domain.customer.repository.DemandMatchExclusionRepository;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.MemberDisplayNames;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class DemandMatchVanishedCustomerTest {

  private static final StaffPrincipal OWNER = new StaffPrincipal(1L, 2L, 3L, "대표", StaffRole.OWNER);

  private final DemandMatchExclusionRepository exclusions =
      mock(DemandMatchExclusionRepository.class);
  private final CustomerReadRepository reads = mock(CustomerReadRepository.class);
  private final CustomerRepository customers = mock(CustomerRepository.class);
  private final DemandMatchExclusionService service =
      new DemandMatchExclusionService(
          exclusions,
          reads,
          new CustomerGuard(customers, reads, mock(ManagingMemberDirectory.class)),
          mock(MemberDisplayNames.class),
          Clock.systemUTC(),
          mock(PlatformTransactionManager.class));

  @BeforeEach
  void setUp() {
    Customer customer = mock(Customer.class);
    when(customer.getId()).thenReturn(20L);
    when(exclusions.lockProperty(3L, 30L)).thenReturn(true);
    when(reads.findCondition(10L))
        .thenReturn(
            Optional.of(
                new ConditionRow(
                    10L,
                    20L,
                    "SALE",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    Instant.EPOCH,
                    null,
                    null)));
    when(customers.findByIdAndOfficeId(20L, 3L)).thenReturn(Optional.of(customer));
    when(customers.findForUpdate(20L, 3L)).thenReturn(Optional.of(customer));
  }

  @Test
  void 고객을_확인한_직후_사라지면_빼기와_되돌리기와_이력이_모두_없는_조건으로_답한다() {
    when(reads.findFinalCustomerId(3L, 20L)).thenReturn(Optional.empty());

    for (ThrowingCallable call :
        List.<ThrowingCallable>of(
            () -> service.exclude(OWNER, 10L, 30L, null),
            () -> service.restore(OWNER, 10L, 30L),
            () -> service.history(OWNER, 10L, null, null))) {
      assertThat(catchThrowableOfType(BusinessException.class, call).getErrorCode())
          .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  @Test
  void 최종_고객이_잠글_때마다_바뀌면_세_번만_시도하고_다시_시도하라고_답한다() {
    when(reads.findFinalCustomerId(3L, 20L))
        .thenReturn(
            Optional.of(20L),
            Optional.of(21L),
            Optional.of(20L),
            Optional.of(21L),
            Optional.of(20L),
            Optional.of(21L));

    assertThat(
            catchThrowableOfType(
                    BusinessException.class, () -> service.exclude(OWNER, 10L, 30L, null))
                .getErrorCode())
        .isEqualTo(ErrorCode.VERSION_CONFLICT);
    verify(customers, times(3)).findForUpdate(20L, 3L);
    verify(exclusions, never())
        .insertIfAbsent(anyLong(), anyLong(), anyLong(), any(), anyLong(), any());
  }
}
