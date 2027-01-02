package com.sairo.be.domain.home.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.home.dto.response.HomeOverviewResponse;
import com.sairo.be.domain.home.dto.response.HomeOverviewResponse.OverviewItem;
import com.sairo.be.domain.home.dto.response.HomeOverviewResponse.OverviewSection;
import com.sairo.be.domain.home.entity.TaskImportance;
import com.sairo.be.domain.home.repository.HomeOverviewRepository;
import com.sairo.be.domain.home.repository.HomeOverviewRepository.Limits;
import com.sairo.be.domain.home.repository.HomeOverviewRepository.Row;
import com.sairo.be.domain.home.repository.HomeOverviewRepository.Section;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class HomeOverviewService {

  static final int PRIORITY_LIMIT = 10;
  static final int TODAY_LIMIT = 20;
  static final int WAITING_LIMIT = 10;
  static final int RECENT_LIMIT = 10;
  static final int RECENT_KEEP = 50;
  private static final int HIGH = TaskImportance.HIGH.level();
  private static final Set<String> TARGET_TYPES =
      Set.of("CUSTOMER", "PROPERTY", "CONTRACT", "VISIT");
  private static final Comparator<Row> BY_TIME =
      Comparator.comparing(Row::at, Comparator.nullsFirst(Comparator.naturalOrder()))
          .thenComparing(Row::kind)
          .thenComparingLong(Row::id);

  private final HomeOverviewRepository repository;
  private final MemberDisplayNames displayNames;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;

  public HomeOverviewService(
      HomeOverviewRepository repository,
      MemberDisplayNames displayNames,
      AdvisoryLock advisoryLock,
      Clock clock) {
    this.repository = repository;
    this.displayNames = displayNames;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public HomeOverviewResponse overview(StaffPrincipal principal, boolean mine) {
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Instant now = clock.instant();
    LocalDate today = TimeRules.displayDate(now);
    List<Row> rows =
        repository.rows(
            principal.officeId(),
            principal.membershipId(),
            deputy || mine ? principal.membershipId() : null,
            deputy,
            principal.role() == StaffRole.AGENT ? principal.membershipId() : null,
            today,
            TimeRules.startOfDisplayDay(today),
            TimeRules.endOfDisplayDayExclusive(today),
            now,
            new Limits(TODAY_LIMIT + 1, WAITING_LIMIT + 1, RECENT_LIMIT + 1, PRIORITY_LIMIT + 1));
    Map<Section, List<Row>> sections = rows.stream().collect(Collectors.groupingBy(Row::section));
    Map<Long, String> names =
        displayNames.names(
            principal.officeId(), rows.stream().map(Row::memberId).collect(Collectors.toSet()));
    List<Row> waiting = sorted(sections, Section.WAITING, BY_TIME);
    Map<Long, String> links = customerLinkStates(waiting, now);

    List<Row> todayRows = sorted(sections, Section.TODAY, BY_TIME);
    Comparator<Row> byDate = Comparator.comparing(Row::date).thenComparing(BY_TIME);
    List<Row> overdue = sorted(sections, Section.OVERDUE, byDate);
    List<Row> priority = new ArrayList<>(sorted(sections, Section.PROBLEM, BY_TIME));
    priority.addAll(sorted(sections, Section.UPCOMING, BY_TIME));
    priority.addAll(sorted(sections, Section.HIGH, byDate));
    Stream.concat(overdue.stream(), todayRows.stream())
        .filter(row -> "TASK".equals(row.kind()) && row.importance() != HIGH)
        .forEach(priority::add);
    return new HomeOverviewResponse(
        today,
        priority.stream().limit(PRIORITY_LIMIT).map(row -> item(row, names)).toList(),
        priority.size() > PRIORITY_LIMIT,
        section(todayRows, TODAY_LIMIT, names),
        section(overdue, TODAY_LIMIT, names),
        new OverviewSection(
            waiting.stream()
                .limit(WAITING_LIMIT)
                .map(row -> item(row, names, customerTime(row) ? links.get(row.id()) : null))
                .toList(),
            waiting.size() > WAITING_LIMIT),
        section(sorted(sections, Section.RECENT, BY_TIME.reversed()), RECENT_LIMIT, names),
        section(sorted(sections, Section.RECONTACT, byDate), TODAY_LIMIT, names));
  }

  @Transactional
  public void opened(StaffPrincipal principal, JsonNode body) {
    CustomerInput.requireObject(body, Set.of("targetType", "targetId"));
    String type = CustomerInput.requiredText(body, "targetType", 10, false);
    if (!TARGET_TYPES.contains(type)) {
      throw CustomerInput.invalid("targetType", FieldErrorCode.INVALID_FORMAT, "대상 종류가 올바르지 않습니다.");
    }
    long id = CustomerInput.requiredLong(body, "targetId");
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    if (deputy && !"VISIT".equals(type)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (!repository.lockTarget(
        principal.officeId(), type, id, deputy ? principal.membershipId() : null)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    advisoryLock.lockForTransaction("recent-record:" + principal.membershipId());
    repository.opened(
        principal.officeId(), principal.membershipId(), type, id, clock.instant(), RECENT_KEEP);
  }

  private Map<Long, String> customerLinkStates(List<Row> waiting, Instant now) {
    List<Long> ids =
        waiting.stream()
            .limit(WAITING_LIMIT)
            .filter(HomeOverviewService::customerTime)
            .map(Row::id)
            .toList();
    Map<Long, Instant> expiries = repository.customerLinkExpiries(ids);
    return ids.stream()
        .collect(
            Collectors.toMap(
                Function.identity(),
                id -> {
                  Instant expiresAt = expiries.get(id);
                  if (expiresAt == null) {
                    return "NOT_ISSUED";
                  }
                  return expiresAt.isAfter(now) ? "OPEN" : "EXPIRED";
                }));
  }

  private static boolean customerTime(Row row) {
    return "CUSTOMER_TIME".equals(row.reason());
  }

  private static List<Row> sorted(
      Map<Section, List<Row>> sections, Section section, Comparator<Row> order) {
    return sections.getOrDefault(section, List.of()).stream().sorted(order).toList();
  }

  private static OverviewSection section(List<Row> rows, int limit, Map<Long, String> names) {
    return new OverviewSection(
        rows.stream().limit(limit).map(row -> item(row, names)).toList(), rows.size() > limit);
  }

  private static OverviewItem item(Row row, Map<Long, String> names) {
    return item(row, names, null);
  }

  private static OverviewItem item(Row row, Map<Long, String> names, String customerLinkState) {
    return new OverviewItem(
        row.kind(),
        row.id(),
        row.parentId(),
        row.date(),
        row.at() == null ? null : TimeRules.toDisplayOffset(row.at()),
        row.title(),
        row.subtitle(),
        row.status(),
        row.reason(),
        row.memberId(),
        row.memberId() == null ? null : names.get(row.memberId()),
        row.sourceType(),
        row.sourceId(),
        row.importance() == null ? null : TaskImportance.nameOf(row.importance()),
        customerLinkState);
  }
}
