package com.sairo.be.domain.home.service;

import com.sairo.be.domain.home.dto.response.CalendarResponses.CalendarDays;
import com.sairo.be.domain.home.dto.response.CalendarResponses.CalendarItems;
import com.sairo.be.domain.home.dto.response.CalendarResponses.Day;
import com.sairo.be.domain.home.dto.response.CalendarResponses.Item;
import com.sairo.be.domain.home.repository.CalendarRepository;
import com.sairo.be.domain.home.repository.CalendarRepository.Cursor;
import com.sairo.be.domain.home.repository.CalendarRepository.Filter;
import com.sairo.be.domain.home.repository.CalendarRepository.ItemRow;
import com.sairo.be.domain.home.repository.CalendarRepository.Kind;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.TaskKinds;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class CalendarService {

  static final int MAX_DAYS = 42;

  private final CalendarRepository repository;
  private final RecordScope recordScope;
  private final MemberDisplayNames displayNames;
  private final TaskKinds taskKinds;
  private final Clock clock;

  public CalendarService(
      CalendarRepository repository,
      RecordScope recordScope,
      MemberDisplayNames displayNames,
      TaskKinds taskKinds,
      Clock clock) {
    this.repository = repository;
    this.recordScope = recordScope;
    this.displayNames = displayNames;
    this.taskKinds = taskKinds;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public CalendarDays days(
      StaffPrincipal principal,
      LocalDate from,
      LocalDate to,
      List<String> types,
      Long memberId,
      boolean includeDone) {
    Filter filter = filter(principal, from, to, types, memberId, includeDone);
    if (filter.kinds().isEmpty()) {
      return new CalendarDays(from, to, List.of());
    }
    Map<LocalDate, long[]> counts = new TreeMap<>();
    repository
        .counts(filter)
        .forEach(
            row ->
                counts.computeIfAbsent(row.date(), key -> new long[4])[row.kind().group()] +=
                    row.count());
    return new CalendarDays(
        from,
        to,
        counts.entrySet().stream()
            .map(
                entry -> {
                  long[] value = entry.getValue();
                  return new Day(entry.getKey(), value[0], value[1], value[2], value[3]);
                })
            .toList());
  }

  @Transactional(readOnly = true)
  public CalendarItems items(
      StaffPrincipal principal,
      LocalDate from,
      LocalDate to,
      List<String> types,
      Long memberId,
      boolean includeDone,
      String cursor,
      int size) {
    Filter filter = filter(principal, from, to, types, memberId, includeDone);
    Cursor after = decode(cursor);
    if (filter.kinds().isEmpty()) {
      return new CalendarItems(List.of(), null, false);
    }
    List<ItemRow> rows = repository.items(filter, after, size + 1);
    boolean hasNext = rows.size() > size;
    List<ItemRow> shown = hasNext ? rows.subList(0, size) : rows;
    Map<Long, String> names =
        displayNames.names(
            principal.officeId(),
            shown.stream().map(ItemRow::memberId).collect(Collectors.toSet()));
    return new CalendarItems(
        shown.stream().map(row -> item(row, names)).toList(),
        hasNext ? encode(shown.get(shown.size() - 1)) : null,
        hasNext);
  }

  private Item item(ItemRow row, Map<Long, String> names) {
    return new Item(
        row.kind().name(),
        row.id(),
        row.parentId(),
        row.date(),
        row.minute() < 0 ? null : LocalTime.of(row.minute() / 60, row.minute() % 60),
        row.startAt() == null ? null : TimeRules.toDisplayOffset(row.startAt()),
        row.endAt() == null ? null : TimeRules.toDisplayOffset(row.endAt()),
        row.title(),
        row.status(),
        row.done(),
        row.memberId(),
        names.get(row.memberId()),
        taskKinds.shown(row.taskKind()));
  }

  private Filter filter(
      StaffPrincipal principal,
      LocalDate from,
      LocalDate to,
      List<String> types,
      Long memberId,
      boolean includeDone) {
    if (from.getYear() < 1 || to.getYear() > 9999) {
      throw invalid("from", FieldErrorCode.OUT_OF_RANGE, "날짜 범위가 올바르지 않습니다.");
    }
    long span = ChronoUnit.DAYS.between(from, to);
    if (span < 0 || span >= MAX_DAYS) {
      throw invalid("to", FieldErrorCode.OUT_OF_RANGE, "시작일부터 최대 " + MAX_DAYS + "일까지 볼 수 있습니다.");
    }
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Long visibleTo = recordScope.member(principal);
    Set<Kind> kinds = kinds(types);
    if (deputy) {
      kinds.removeIf(Kind::contractSide);
    }
    return new Filter(
        principal.officeId(),
        deputy || visibleTo != null ? principal.membershipId() : memberId,
        from,
        to,
        kinds,
        includeDone,
        TimeRules.displayDate(clock.instant()),
        principal.role() == StaffRole.AGENT ? principal.membershipId() : null,
        visibleTo);
  }

  private static Set<Kind> kinds(List<String> types) {
    Set<Kind> kinds = EnumSet.noneOf(Kind.class);
    if (types == null || types.isEmpty()) {
      kinds.addAll(EnumSet.allOf(Kind.class));
      return kinds;
    }
    for (String type : types) {
      int group =
          switch (type) {
            case "TASK" -> 0;
            case "VISIT" -> 1;
            case "CONTRACT" -> 2;
            case "SETTLEMENT" -> 3;
            default ->
                throw invalid(
                    "types",
                    FieldErrorCode.INVALID_FORMAT,
                    "types는 TASK, VISIT, CONTRACT, SETTLEMENT만 쓸 수 있습니다.");
          };
      for (Kind kind : Kind.values()) {
        if (kind.group() == group) {
          kinds.add(kind);
        }
      }
    }
    return kinds;
  }

  private static String encode(ItemRow row) {
    return row.date() + "." + row.minute() + "." + row.kind().ordinal() + "." + row.id();
  }

  private static Cursor decode(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String[] parts = raw.split("\\.", -1);
    if (raw.length() > 60 || parts.length != 4) {
      throw invalidCursor();
    }
    try {
      int minute = Integer.parseInt(parts[1]);
      int kind = Integer.parseInt(parts[2]);
      long id = Long.parseLong(parts[3]);
      LocalDate date = LocalDate.parse(parts[0]);
      if (minute < -1 || minute >= 1440 || kind < 0 || kind >= Kind.values().length || id < 1) {
        throw invalidCursor();
      }
      return new Cursor(date, minute, kind, id);
    } catch (NumberFormatException | DateTimeException e) {
      throw invalidCursor();
    }
  }

  private static BusinessException invalidCursor() {
    return invalid("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.");
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
