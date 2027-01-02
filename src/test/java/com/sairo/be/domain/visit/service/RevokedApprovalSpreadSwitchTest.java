package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import java.time.Clock;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RevokedApprovalSpreadSwitchTest {

  private static final String SPREAD = "sairo.visit.revocation-spread-enabled=true";

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withBean(
              RevokedApprovalSpreadService.class, () -> mock(RevokedApprovalSpreadService.class))
          .withUserConfiguration(RevokedApprovalSpreadScheduler.class);

  @Test
  void 철회_이어_처리는_주기_작업과_전용_설정을_모두_켜야_돈다() {
    runner
        .withPropertyValues("sairo.batch.enabled=true")
        .run(context -> assertThat(context).doesNotHaveBean(RevokedApprovalSpreadScheduler.class));
    runner
        .withPropertyValues("sairo.batch.enabled=false", SPREAD)
        .run(context -> assertThat(context).doesNotHaveBean(RevokedApprovalSpreadScheduler.class));
    runner
        .withPropertyValues("sairo.batch.enabled=true", SPREAD)
        .run(context -> assertThat(context).hasSingleBean(RevokedApprovalSpreadScheduler.class));
  }

  @Test
  void 한_조율이_실패해도_나머지를_처리하고_다음_묶음으로_넘어간다() {
    ScheduleItemRepository items = mock(ScheduleItemRepository.class);
    RevokedApprovalSpreadProcessor processor = mock(RevokedApprovalSpreadProcessor.class);
    int size = RevokedApprovalSpreadService.BATCH_SIZE;
    List<Long> first = LongStream.rangeClosed(1, size).boxed().toList();
    when(items.findConfirmedWithRevokedApproval(any(), anyLong(), eq(size)))
        .thenAnswer(
            call ->
                switch ((int) (long) call.<Long>getArgument(1)) {
                  case 0 -> first;
                  case RevokedApprovalSpreadService.BATCH_SIZE -> List.of(size + 1L);
                  default -> throw new AssertionError("예상하지 못한 묶음");
                });
    when(processor.raise(anyLong())).thenReturn(true);
    when(processor.raise(1L)).thenThrow(new IllegalStateException("잠금 실패"));
    when(processor.raise((long) size)).thenThrow(new IllegalStateException("잠금 실패"));

    int raised = new RevokedApprovalSpreadService(items, processor, Clock.systemUTC()).spread();

    assertThat(raised).isEqualTo(size - 1);
  }
}
