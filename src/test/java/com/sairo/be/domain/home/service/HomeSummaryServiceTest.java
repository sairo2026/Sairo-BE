package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.home.repository.HomeSummaryRepository;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.CalendarVisitRow;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.SideReads;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class HomeSummaryServiceTest {

  @Test
  void partialCalendarPagePreservesExactTotalBeyondIntegerRange() {
    var repository = mock(HomeSummaryRepository.class);
    var service =
        new HomeSummaryService(
            repository,
            new SideReads(mock(PlatformTransactionManager.class), () -> 10),
            Clock.systemUTC());
    var principal = new StaffPrincipal(1L, 2L, 3L, "대표", StaffRole.OWNER);
    var date = LocalDate.of(2026, 12, 18);
    var from = TimeRules.startOfDisplayDay(date);
    var to = TimeRules.endOfDisplayDayExclusive(date);
    when(repository.calendarVisits(3L, null, from, to, 2, Integer.MAX_VALUE))
        .thenReturn(List.of(new CalendarVisitRow(4L, 5L, from, to, "매물", "SCHEDULED")));

    var result = service.dailyCalendar(principal, date, 2, Integer.MAX_VALUE);

    assertThat(result.visits()).hasSize(1);
    assertThat(result.visitTotal()).isEqualTo(2_147_483_648L);
    verify(repository, never()).calendarVisitCount(3L, null, from, to);
  }
}
