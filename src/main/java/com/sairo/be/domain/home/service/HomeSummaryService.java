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
import com.sairo.be.domain.home.repository.HomeSummaryRepository.PropertyLabel;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.VisitKey;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.SideReads;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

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
  private final SideReads reads;
  private final Clock clock;

  public HomeSummaryService(HomeSummaryRepository repository, SideReads reads, Clock clock) {
    this.repository = repository;
    this.reads = reads;
    this.clock = clock;
  }

  public HomeSummaryResponse summary(StaffPrincipal principal) {
    return summary(principal, null);
  }

  public HomeSummaryResponse summary(StaffPrincipal principal, Integer todayVisitLimit) {
    if (todayVisitLimit != null
        && (todayVisitLimit < 1 || todayVisitLimit > TODAY_VISIT_LIMIT_MAX)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return reads.run(scope -> summary(principal, todayVisitLimit, scope));
  }

  private record Work(
      List<FollowupTask> followups,
      List<OpenTask> openTasks,
      Map<String, Long> coordinations,
      HomeSummaryRepository.SummaryCounts requests,
      Map<LocalDate, Long> taskDays) {}

  private record Visits(List<TodayVisit> items, long total) {}

  private HomeSummaryResponse summary(
      StaffPrincipal principal, Integer todayVisitLimit, SideReads.Scope reading) {
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Long officeId = principal.officeId();
    Long scope = deputy ? principal.membershipId() : null;
    Long sharedViewer = principal.role() == StaffRole.AGENT ? principal.membershipId() : null;
    LocalDate today = TimeRules.displayDate(clock.instant());

    YearMonth month = YearMonth.from(today);
    Supplier<Map<LocalDate, Long>> visitDays =
        reading.beside(() -> visitDays(officeId, scope, month));
    Supplier<Work> work = reading.beside(() -> work(principal, deputy, scope, sharedViewer, today));
    Visits visits = todayVisits(officeId, scope, today, todayVisitLimit, reading);

    Map<String, Long> counts = work.get().coordinations();
    long activeCoordinationCount =
        counts.entrySet().stream()
            .filter(entry -> !FINISHED_COORDINATIONS.contains(entry.getKey()))
            .mapToLong(Map.Entry::getValue)
            .sum();
    List<StatusCount> statusCounts =
        COORDINATION_STATUSES.stream()
            .map(status -> new StatusCount(status, counts.getOrDefault(status, 0L)))
            .toList();

    HomeSummaryRepository.SummaryCounts requests = work.get().requests();
    return new HomeSummaryResponse(
        visits.items(),
        visits.total(),
        work.get().followups(),
        activeCoordinationCount,
        work.get().openTasks(),
        requests.unreadNotifications(),
        requests.unreadVisitNotices(),
        new VisitRequestSummary(
            requests.pending(), requests.revalidationFailed(), requests.timeClosed()),
        statusCounts,
        requests.leaseExpiring(),
        calendar(visitDays.get(), work.get().taskDays()));
  }

  private Visits todayVisits(
      Long officeId, Long scope, LocalDate today, Integer limit, SideReads.Scope reading) {
    Instant from = TimeRules.startOfDisplayDay(today);
    Instant to = TimeRules.endOfDisplayDayExclusive(today);
    if (limit == null) {
      List<TodayVisit> items =
          repository.scheduledVisits(officeId, scope, from, to).stream()
              .map(
                  row ->
                      new TodayVisit(
                          row.itemId(),
                          row.coordinationId(),
                          TimeRules.toDisplayOffset(row.startAt()),
                          visitLocation(row.propertyAddress(), row.propertyName()),
                          row.customerName()))
              .toList();
      return new Visits(items, items.size());
    }
    List<VisitKey> keys = repository.scheduledVisitKeys(officeId, scope, from, to, limit);
    Supplier<Map<Long, PropertyLabel>> properties =
        reading.beside(() -> repository.propertyLabels(officeId, keys));
    Supplier<Map<Long, String>> customers =
        reading.beside(() -> repository.customerNames(officeId, keys));
    long total =
        keys.size() < limit
            ? keys.size()
            : repository.scheduledVisitCount(officeId, scope, from, to);
    List<TodayVisit> items =
        keys.stream()
            .map(
                key -> {
                  PropertyLabel property = properties.get().get(key.propertyId());
                  return new TodayVisit(
                      key.itemId(),
                      key.coordinationId(),
                      TimeRules.toDisplayOffset(key.startAt()),
                      property == null
                          ? visitLocation(null, null)
                          : visitLocation(property.address(), property.name()),
                      customers.get().get(key.customerId()));
                })
            .toList();
    return new Visits(items, total);
  }

  private Work work(
      StaffPrincipal principal, boolean deputy, Long scope, Long sharedViewer, LocalDate today) {
    Long officeId = principal.officeId();
    List<FollowupTask> followups =
        deputy
            ? List.of()
            : repository.openFollowups(officeId).stream()
                .map(
                    row ->
                        new FollowupTask(row.id(), FOLLOWUP_TITLE, row.dueDate(), row.contractId()))
                .toList();

    List<OpenTask> openTasks =
        repository.openTasks(officeId, scope, today, deputy, OPEN_TASK_LIMIT, sharedViewer).stream()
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

    Map<String, Long> coordinations = repository.coordinationStatusCounts(officeId, scope);
    HomeSummaryRepository.SummaryCounts requests =
        repository.summaryCounts(
            officeId,
            scope,
            principal.userId(),
            principal.membershipId(),
            today,
            today.plusDays(LEASE_WINDOW_DAYS));
    return new Work(
        followups,
        openTasks,
        coordinations,
        requests,
        taskDays(officeId, scope, deputy, YearMonth.from(today), sharedViewer));
  }

  private Map<LocalDate, Long> visitDays(Long officeId, Long scope, YearMonth month) {
    return repository.calendarVisitDays(
        officeId,
        scope,
        TimeRules.startOfDisplayDay(month.atDay(1)),
        TimeRules.endOfDisplayDayExclusive(month.atEndOfMonth()));
  }

  private Map<LocalDate, Long> taskDays(
      Long officeId, Long scope, boolean deputy, YearMonth month, Long sharedViewer) {
    return repository.calendarTaskDays(
        officeId, scope, month.atDay(1), month.atEndOfMonth(), deputy, sharedViewer);
  }

  private static List<CalendarDay> calendar(
      Map<LocalDate, Long> visits, Map<LocalDate, Long> tasks) {
    var dates = new TreeSet<>(visits.keySet());
    dates.addAll(tasks.keySet());
    return dates.stream()
        .map(
            date ->
                new CalendarDay(date, visits.getOrDefault(date, 0L), tasks.getOrDefault(date, 0L)))
        .toList();
  }

  private static String visitLocation(String address, String propertyName) {
    if (address != null && !address.isBlank()) {
      return address;
    }
    return propertyName == null || propertyName.isBlank() ? "방문 장소" : propertyName;
  }

  public HomeCalendarResponse dailyCalendar(StaffPrincipal principal, LocalDate date) {
    return dailyCalendar(principal, date, null, null);
  }

  public HomeCalendarResponse dailyCalendar(
      StaffPrincipal principal, LocalDate date, Integer visitLimit, Integer visitOffset) {
    if (date.getYear() < 1 || date.getYear() > 9999) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    if ((visitLimit != null && (visitLimit < 1 || visitLimit > TODAY_VISIT_LIMIT_MAX))
        || (visitOffset != null && (visitOffset < 0 || visitLimit == null))) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return reads.run(reading -> dailyCalendar(principal, date, visitLimit, visitOffset, reading));
  }

  private HomeCalendarResponse dailyCalendar(
      StaffPrincipal principal,
      LocalDate date,
      Integer visitLimit,
      Integer visitOffset,
      SideReads.Scope reading) {
    int offset = visitOffset == null ? 0 : visitOffset;
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Long office = principal.officeId();
    Long scope = deputy ? principal.membershipId() : null;
    Long sharedViewer = principal.role() == StaffRole.AGENT ? principal.membershipId() : null;
    YearMonth month = YearMonth.from(date);
    Supplier<Map<LocalDate, Long>> visitDays =
        reading.beside(() -> visitDays(office, scope, month));
    Supplier<DayTasks> tasks =
        reading.beside(
            () ->
                new DayTasks(
                    repository.calendarTasks(office, scope, date, deputy, sharedViewer).stream()
                        .map(
                            row ->
                                new HomeCalendarResponse.Task(
                                    row.id(),
                                    row.title(),
                                    row.dueDate(),
                                    row.dueTime(),
                                    row.sourceType(),
                                    row.sourceId()))
                        .toList(),
                    taskDays(office, scope, deputy, month, sharedViewer)));
    Instant from = TimeRules.startOfDisplayDay(date);
    Instant to = TimeRules.endOfDisplayDayExclusive(date);
    List<HomeCalendarResponse.Visit> visits;
    if (visitLimit == null) {
      visits =
          repository.calendarVisits(office, scope, from, to).stream()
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
    } else {
      List<VisitKey> keys =
          repository.calendarVisitKeys(office, scope, from, to, visitLimit, offset);
      Map<Long, PropertyLabel> properties = repository.propertyLabels(office, keys);
      visits =
          keys.stream()
              .map(
                  key -> {
                    PropertyLabel property = properties.get(key.propertyId());
                    return new HomeCalendarResponse.Visit(
                        key.itemId(),
                        key.coordinationId(),
                        TimeRules.toDisplayOffset(key.startAt()),
                        TimeRules.toDisplayOffset(key.endAt()),
                        property == null ? null : property.name(),
                        key.status());
                  })
              .toList();
    }
    long visitTotal =
        visitLimit == null || (!visits.isEmpty() && visits.size() < visitLimit)
            ? (long) offset + visits.size()
            : repository.calendarVisitCount(office, scope, from, to);
    return new HomeCalendarResponse(
        date,
        calendar(visitDays.get(), tasks.get().days()),
        visits,
        visitTotal,
        tasks.get().items());
  }

  private record DayTasks(List<HomeCalendarResponse.Task> items, Map<LocalDate, Long> days) {}
}
