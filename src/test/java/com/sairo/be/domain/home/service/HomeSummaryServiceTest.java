package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.home.repository.HomeSummaryRepository;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.CalendarVisitRow;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.SummaryCounts;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.VisitRow;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class HomeSummaryServiceTest {

  @Test
  void partialCalendarPagePreservesExactTotalBeyondIntegerRange() {
    var repository = mock(HomeSummaryRepository.class);
    var service = new HomeSummaryService(repository, Clock.systemUTC());
    var principal = new StaffPrincipal(1L, 2L, 3L, "대표", StaffRole.OWNER);
    var date = LocalDate.of(2026, 12, 18);
    var from = TimeRules.startOfDisplayDay(date);
    var to = TimeRules.endOfDisplayDayExclusive(date);
    when(repository.calendarVisits(3L, null, from, to, 2, Integer.MAX_VALUE))
        .thenReturn(List.of(new CalendarVisitRow(4L, 5L, from, to, "매물", "CONFIRMED")));

    var result = service.dailyCalendar(principal, date, 2, Integer.MAX_VALUE);

    assertThat(result.visits()).hasSize(1);
    assertThat(result.visitTotal()).isEqualTo(2_147_483_648L);
    verify(repository, never()).calendarVisitCount(3L, null, from, to);
  }

  @Test
  void 오늘_방문이_한도보다_적으면_건수를_따로_세지_않는다() {
    var repository = mock(HomeSummaryRepository.class);
    var service = new HomeSummaryService(repository, Clock.systemUTC());
    var principal = new StaffPrincipal(1L, 2L, 3L, "대표", StaffRole.OWNER);
    var visit = new VisitRow(4L, 5L, Instant.now(), "주소", "매물", "고객");
    when(repository.summaryCounts(any(), any(), any(), any(), any(), any()))
        .thenReturn(new SummaryCounts(0, 0, 0, 0, 0, 0));
    when(repository.scheduledVisits(eq(3L), isNull(), any(), any(), eq(2)))
        .thenReturn(List.of(visit))
        .thenReturn(List.of(visit, visit));
    when(repository.scheduledVisitCount(eq(3L), isNull(), any(), any())).thenReturn(7L);

    assertThat(service.summary(principal, 2).todayScheduledVisitCount()).isEqualTo(1);
    verify(repository, never()).scheduledVisitCount(any(), any(), any(), any());

    assertThat(service.summary(principal, 2).todayScheduledVisitCount()).isEqualTo(7);
  }
}
