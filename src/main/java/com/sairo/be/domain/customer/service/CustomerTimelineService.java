package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.CustomerTimelineResponse;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.CustomerTimelineRepository;
import com.sairo.be.domain.customer.repository.CustomerTimelineRepository.Cursor;
import com.sairo.be.domain.customer.repository.CustomerTimelineRepository.EventRow;
import com.sairo.be.domain.customer.repository.CustomerTimelineRepository.Kind;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.TaskKinds;
import com.sairo.be.global.support.TimeRules;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class CustomerTimelineService {

  private final CustomerGuard guard;
  private final CustomerReadRepository readRepository;
  private final CustomerTimelineRepository repository;
  private final MemberDisplayNames displayNames;
  private final RecordScope recordScope;
  private final TaskKinds taskKinds;

  public CustomerTimelineService(
      CustomerGuard guard,
      CustomerReadRepository readRepository,
      CustomerTimelineRepository repository,
      MemberDisplayNames displayNames,
      RecordScope recordScope,
      TaskKinds taskKinds) {
    this.guard = guard;
    this.readRepository = readRepository;
    this.repository = repository;
    this.displayNames = displayNames;
    this.recordScope = recordScope;
    this.taskKinds = taskKinds;
  }

  @Transactional(readOnly = true)
  public CustomerTimelineResponse timeline(
      StaffPrincipal principal, Long customerId, List<String> types, String cursor, int size) {
    long officeId = principal.officeId();
    Set<Kind> kinds = kinds(types);
    Cursor after = decode(cursor);
    guard.find(officeId, customerId);
    long finalId = readRepository.finalCustomerId(officeId, customerId);
    List<EventRow> rows =
        repository.events(
            officeId,
            readRepository.mergedSet(officeId, finalId),
            kinds,
            after,
            size + 1,
            principal.role() == StaffRole.AGENT ? principal.membershipId() : null,
            recordScope.member(principal));
    boolean hasNext = rows.size() > size;
    List<EventRow> shown = hasNext ? rows.subList(0, size) : rows;
    Set<Long> members = new HashSet<>();
    shown.forEach(
        row -> {
          members.add(row.actorId());
          members.add(row.subjectId());
        });
    Map<Long, String> names = displayNames.names(officeId, members);
    return new CustomerTimelineResponse(
        finalId,
        shown.stream().map(row -> item(row, names)).toList(),
        hasNext ? encode(shown.get(shown.size() - 1)) : null,
        hasNext);
  }

  private CustomerTimelineResponse.Item item(EventRow row, Map<Long, String> names) {
    String detail = row.detail();
    boolean truncated =
        detail != null
            && detail.codePointCount(0, detail.length()) > CustomerTimelineRepository.DETAIL_LIMIT;
    return new CustomerTimelineResponse.Item(
        row.kind().name(),
        TimeRules.toDisplayOffset(row.at()),
        row.sourceId(),
        row.title(),
        truncated
            ? detail.substring(
                0, detail.offsetByCodePoints(0, CustomerTimelineRepository.DETAIL_LIMIT))
            : detail,
        truncated,
        row.fromStatus(),
        row.toStatus(),
        row.actorId() == null ? null : names.get(row.actorId()),
        row.subjectId() == null ? null : names.get(row.subjectId()),
        "TASK".equals(row.kind().group()) ? taskKinds.shown(row.label()) : null,
        row.kind() == Kind.CONSULTATION ? row.label() : null);
  }

  private static Set<Kind> kinds(List<String> types) {
    if (types == null || types.isEmpty()) {
      return EnumSet.allOf(Kind.class);
    }
    Set<Kind> kinds = EnumSet.noneOf(Kind.class);
    for (String type : types) {
      boolean known = false;
      for (Kind kind : Kind.values()) {
        if (kind.group().equals(type)) {
          kinds.add(kind);
          known = true;
        }
      }
      if (!known) {
        throw CustomerInput.invalid("types", FieldErrorCode.INVALID_FORMAT, "기록 종류가 올바르지 않습니다.");
      }
    }
    return kinds;
  }

  private static String encode(EventRow row) {
    long micros = ChronoUnit.MICROS.between(Instant.EPOCH, row.at());
    return micros + "." + row.kind().ordinal() + "." + row.id();
  }

  private static Cursor decode(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String[] parts = raw.split("\\.", -1);
    if (raw.length() > 60 || parts.length != 3) {
      throw invalidCursor();
    }
    try {
      Instant at = Instant.EPOCH.plus(Long.parseLong(parts[0]), ChronoUnit.MICROS);
      int kind = Integer.parseInt(parts[1]);
      long id = Long.parseLong(parts[2]);
      int year = TimeRules.displayDate(at).getYear();
      if (kind < 0 || kind >= Kind.values().length || id < 1 || year < 1 || year > 9999) {
        throw invalidCursor();
      }
      return new Cursor(at, kind, id);
    } catch (NumberFormatException | ArithmeticException | DateTimeException e) {
      throw invalidCursor();
    }
  }

  private static BusinessException invalidCursor() {
    return CustomerInput.invalid("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.");
  }
}
