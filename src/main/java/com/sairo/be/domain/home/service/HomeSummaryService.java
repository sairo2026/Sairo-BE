package com.sairo.be.domain.home.service;

import com.sairo.be.domain.home.dto.response.HomeCalendarResponse;
import com.sairo.be.domain.home.dto.response.HomeSummaryResponse;
import com.sairo.be.domain.home.dto.response.HomeSummaryResponse.CalendarDay;
import com.sairo.be.domain.home.dto.response.HomeSummaryResponse.FollowupTask;
import com.sairo.be.domain.home.dto.response.HomeSummaryResponse.OpenTask;
import com.sairo.be.domain.home.dto.response.HomeSummaryResponse.StatusCount;
import com.sairo.be.domain.home.dto.response.HomeSummaryResponse.TodayVisit;
import com.sairo.be.domain.home.dto.response.HomeSummaryResponse.VisitRequestSummary;
import com.sairo.be.domain.home.repository.HomeSummaryRepository;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.DayCount;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 홈 대시보드(HOME-01)다. 중개보조원은 본인이 담당인 조율과 본인 업무만 집계하고 계약 지표는 비운다. */
@Profile("!migrate")
@Service
public class HomeSummaryService {

  /** 조율 상태 9개를 API 명세서 순서대로 모두 돌려준다. */
  private static final Set<String> FINISHED_COORDINATIONS =
      Set.of("VISIT_COMPLETED", "VISIT_INCOMPLETE", "CANCELLED");

  static final List<String> COORDINATION_STATUSES =
      List.of(
          "TIME_COLLECTING",
          "COORDINATABLE",
          "FINAL_CONFIRMATION_REQUIRED",
          "APPLYING",
          "CONFIRMED",
          "RESCHEDULE_REQUIRED",
          "VISIT_COMPLETED",
          "VISIT_INCOMPLETE",
          "CANCELLED");

  static final String FOLLOWUP_TITLE = "임대 만기 D-90 후속업무";
  static final int OPEN_TASK_LIMIT = 100;
  static final int TODAY_VISIT_LIMIT_MAX = 100;
  static final int LEASE_WINDOW_DAYS = 90;

  private final HomeSummaryRepository repository;
  private final RecordScope recordScope;
  private final Clock clock;

  public HomeSummaryService(
      HomeSummaryRepository repository, RecordScope recordScope, Clock clock) {
    this.repository = repository;
    this.recordScope = recordScope;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public HomeSummaryResponse summary(StaffPrincipal principal) {
    return summary(principal, null);
  }

  @Transactional(readOnly = true)
  public HomeSummaryResponse summary(StaffPrincipal principal, Integer todayVisitLimit) {
    if (todayVisitLimit != null
        && (todayVisitLimit < 1 || todayVisitLimit > TODAY_VISIT_LIMIT_MAX)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Long officeId = principal.officeId();
    Long visibleTo = recordScope.member(principal);
    Long scope = deputy ? principal.membershipId() : visibleTo;
    Long sharedViewer = principal.role() == StaffRole.AGENT ? principal.membershipId() : null;
    LocalDate today = TimeRules.displayDate(clock.instant());

    List<TodayVisit> visits =
        repository
            .scheduledVisits(
                officeId,
                scope,
                TimeRules.startOfDisplayDay(today),
                TimeRules.endOfDisplayDayExclusive(today),
                todayVisitLimit,
                visibleTo)
            .stream()
            .map(
                row ->
                    new TodayVisit(
                        row.itemId(),
                        row.coordinationId(),
                        TimeRules.toDisplayOffset(row.startAt()),
                        visitLocation(row.propertyAddress(), row.propertyName()),
                        row.customerName()))
            .toList();

    List<FollowupTask> followups =
        deputy
            ? List.of()
            : repository.openFollowups(officeId, visibleTo).stream()
                .map(
                    row ->
                        new FollowupTask(row.id(), FOLLOWUP_TITLE, row.dueDate(), row.contractId()))
                .toList();

    List<OpenTask> openTasks =
        repository
            .openTasks(officeId, scope, today, deputy, OPEN_TASK_LIMIT, sharedViewer, visibleTo)
            .stream()
            .map(
                row ->
                    new OpenTask(
                        row.id(),
                        row.title(),
                        row.dueDate(),
                        row.status(),
                        row.assigneeId(),
                        row.assigneeName(),
                        row.dueDate().isBefore(today),
                        row.sourceType(),
                        row.sourceId()))
            .toList();

    Map<String, Long> counts = repository.coordinationStatusCounts(officeId, scope);
    long activeCoordinationCount =
        counts.entrySet().stream()
            .filter(entry -> !FINISHED_COORDINATIONS.contains(entry.getKey()))
            .mapToLong(Map.Entry::getValue)
            .sum();
    List<StatusCount> statusCounts =
        COORDINATION_STATUSES.stream()
            .map(status -> new StatusCount(status, counts.getOrDefault(status, 0L)))
            .toList();

    HomeSummaryRepository.SummaryCounts requests =
        repository.summaryCounts(
            officeId,
            scope,
            principal.userId(),
            principal.membershipId(),
            today,
            today.plusDays(LEASE_WINDOW_DAYS),
            visibleTo != null);

    long visitCount =
        todayVisitLimit == null || visits.size() < todayVisitLimit
            ? visits.size()
            : repository.scheduledVisitCount(
                officeId,
                scope,
                TimeRules.startOfDisplayDay(today),
                TimeRules.endOfDisplayDayExclusive(today));

    return new HomeSummaryResponse(
        visits,
        visitCount,
        followups,
        activeCoordinationCount,
        openTasks,
        requests.unreadNotifications(),
        requests.unreadVisitNotices(),
        new VisitRequestSummary(
            requests.pending(), requests.revalidationFailed(), requests.timeClosed()),
        statusCounts,
        requests.leaseExpiring(),
        calendar(officeId, scope, deputy, YearMonth.from(today), sharedViewer));
  }

  private List<CalendarDay> calendar(
      Long officeId, Long scope, boolean deputy, YearMonth month, Long sharedViewer) {
    LocalDate first = month.atDay(1);
    LocalDate last = month.atEndOfMonth();
    TreeMap<LocalDate, long[]> days = new TreeMap<>();
    for (DayCount day :
        repository.calendarDays(
            officeId,
            scope,
            TimeRules.startOfDisplayDay(first),
            TimeRules.endOfDisplayDayExclusive(last),
            first,
            last,
            deputy,
            sharedViewer)) {
      long[] counts = days.computeIfAbsent(day.date(), key -> new long[2]);
      counts[0] += day.visitCount();
      counts[1] += day.taskCount();
    }
    List<CalendarDay> result = new ArrayList<>();
    days.forEach((date, values) -> result.add(new CalendarDay(date, values[0], values[1])));
    return result;
  }

  private static String visitLocation(String address, String propertyName) {
    if (address != null && !address.isBlank()) {
      return address;
    }
    return propertyName == null || propertyName.isBlank() ? "방문 장소" : propertyName;
  }

  @Transactional(readOnly = true)
  public HomeCalendarResponse dailyCalendar(StaffPrincipal principal, LocalDate date) {
    return dailyCalendar(principal, date, null, null);
  }

  @Transactional(readOnly = true)
  public HomeCalendarResponse dailyCalendar(
      StaffPrincipal principal, LocalDate date, Integer visitLimit, Integer visitOffset) {
    if (date.getYear() < 1 || date.getYear() > 9999) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    if ((visitLimit != null && (visitLimit < 1 || visitLimit > TODAY_VISIT_LIMIT_MAX))
        || (visitOffset != null && (visitOffset < 0 || visitLimit == null))) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    int offset = visitOffset == null ? 0 : visitOffset;
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Long office = principal.officeId();
    Long visibleTo = recordScope.member(principal);
    Long scope = deputy ? principal.membershipId() : visibleTo;
    Long sharedViewer = principal.role() == StaffRole.AGENT ? principal.membershipId() : null;
    var visits =
        repository
            .calendarVisits(
                office,
                scope,
                TimeRules.startOfDisplayDay(date),
                TimeRules.endOfDisplayDayExclusive(date),
                visitLimit,
                offset,
                visibleTo)
            .stream()
            .map(
                row ->
                    new HomeCalendarResponse.Visit(
                        row.itemId(),
                        row.coordinationId(),
                        TimeRules.toDisplayOffset(row.startAt()),
                        TimeRules.toDisplayOffset(row.endAt()),
                        row.propertyName(),
                        row.status()))
            .toList();
    var tasks =
        repository.calendarTasks(office, scope, date, deputy, sharedViewer, visibleTo).stream()
            .map(
                row ->
                    new HomeCalendarResponse.Task(
                        row.id(),
                        row.title(),
                        row.dueDate(),
                        row.dueTime(),
                        row.sourceType(),
                        row.sourceId()))
            .toList();
    long visitTotal =
        visitLimit == null || (!visits.isEmpty() && visits.size() < visitLimit)
            ? (long) offset + visits.size()
            : repository.calendarVisitCount(
                office,
                scope,
                TimeRules.startOfDisplayDay(date),
                TimeRules.endOfDisplayDayExclusive(date));
    return new HomeCalendarResponse(
        date,
        calendar(office, scope, deputy, YearMonth.from(date), sharedViewer),
        visits,
        visitTotal,
        tasks);
  }
}
