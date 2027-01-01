package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.task.dto.response.RecordScopeResponses.Hidden;
import com.sairo.be.domain.task.dto.response.RecordScopeResponses.HiddenCount;
import com.sairo.be.domain.task.dto.response.RecordScopeResponses.Member;
import com.sairo.be.domain.task.dto.response.RecordScopeResponses.MemberPreview;
import com.sairo.be.domain.task.dto.response.RecordScopeResponses.Preview;
import com.sairo.be.domain.task.dto.response.RecordScopeResponses.Setting;
import com.sairo.be.domain.task.repository.RecordScopeSettingRepository;
import com.sairo.be.domain.task.repository.RecordScopeSettingRepository.HiddenRow;
import com.sairo.be.domain.task.repository.RecordScopeSettingRepository.OfficeRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class RecordScopeSettingService {

  enum StaffScope {
    ALL,
    ASSIGNED_AND_SHARED
  }

  static final int HIDDEN_LIMIT = 500;
  private static final int MAX_MEMBERS = 1_000;

  private record Values(String staffScope, Map<Long, String> members) {

    String of(long membershipId) {
      return members.getOrDefault(membershipId, staffScope);
    }
  }

  private final RecordScopeSettingRepository repository;
  private final MemberDisplayNames displayNames;
  private final AdvisoryLock advisoryLock;
  private final ObjectMapper objectMapper;
  private final Clock clock;
  private final boolean enabled;

  public RecordScopeSettingService(
      RecordScopeSettingRepository repository,
      MemberDisplayNames displayNames,
      AdvisoryLock advisoryLock,
      ObjectMapper objectMapper,
      Clock clock,
      @Value("${sairo.record-scope.settings-enabled:false}") boolean enabled) {
    this.repository = repository;
    this.displayNames = displayNames;
    this.advisoryLock = advisoryLock;
    this.objectMapper = objectMapper;
    this.clock = clock;
    this.enabled = enabled;
  }

  @Transactional(readOnly = true)
  public Setting get(StaffPrincipal principal) {
    long officeId = principal.officeId();
    OfficeRow office = repository.office(officeId).orElse(null);
    return setting(officeId, office, repository.staff(officeId), repository.overrides(officeId));
  }

  @Transactional(readOnly = true)
  public Preview preview(StaffPrincipal principal, JsonNode body) {
    long officeId = principal.officeId();
    List<Long> staff = repository.staff(officeId);
    Values next = values(body, staff);
    Values current = current(repository.office(officeId).orElse(null), officeId);
    List<Long> narrowed =
        staff.stream()
            .filter(id -> StaffScope.ALL.name().equals(current.of(id)))
            .filter(id -> !StaffScope.ALL.name().equals(next.of(id)))
            .toList();
    Map<Long, HiddenRow> hidden =
        repository.hidden(officeId, narrowed, HIDDEN_LIMIT + 1).stream()
            .collect(Collectors.toMap(HiddenRow::membershipId, Function.identity()));
    return new Preview(
        staff.stream()
            .map(
                id ->
                    new MemberPreview(
                        id, current.of(id), next.of(id), hiddenCounts(hidden.get(id))))
            .toList());
  }

  @Transactional
  public Setting save(StaffPrincipal principal, long expectedVersion, JsonNode body) {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    long officeId = principal.officeId();
    advisoryLock.lockForTransaction("record-scope:" + officeId);
    List<Long> staff = repository.staff(officeId);
    Values next = values(body, staff);
    OfficeRow office = repository.office(officeId).orElse(null);
    long version = office == null ? 1 : office.version();
    if (version != expectedVersion) {
      throw BusinessException.versionConflict(version);
    }
    Values current = current(office, officeId);
    if (!current.equals(next)) {
      Instant now = clock.instant();
      repository.save(officeId, next.staffScope(), next.members(), principal.membershipId(), now);
      repository.recordChange(
          officeId, principal.membershipId(), now, version + 1, json(current), json(next));
      office = repository.office(officeId).orElseThrow();
    }
    return setting(officeId, office, staff, next.members());
  }

  private Setting setting(
      long officeId, OfficeRow office, List<Long> staff, Map<Long, String> members) {
    Values values = new Values(office == null ? "ALL" : office.staffScope(), members);
    Set<Long> named = new HashSet<>(staff);
    if (office != null) {
      named.add(office.changedBy());
    }
    Map<Long, String> names = displayNames.names(officeId, named);
    return new Setting(
        values.staffScope(),
        staff.stream()
            .map(id -> new Member(id, names.get(id), members.get(id), values.of(id)))
            .toList(),
        office == null ? 1 : office.version(),
        office == null ? null : office.changedBy(),
        office == null ? null : names.get(office.changedBy()),
        office == null ? null : TimeRules.toDisplayOffset(office.changedAt()));
  }

  private Values current(OfficeRow office, long officeId) {
    return new Values(office == null ? "ALL" : office.staffScope(), repository.overrides(officeId));
  }

  private static Values values(JsonNode body, List<Long> staff) {
    CustomerInput.requireObject(body, Set.of("staffScope", "members"));
    String office = CustomerInput.requiredEnum(body, "staffScope", StaffScope.class).name();
    JsonNode given = body.get("members");
    if (given == null || !given.isArray()) {
      throw CustomerInput.invalid("members", FieldErrorCode.TYPE_MISMATCH, "배열이어야 합니다.");
    }
    if (given.size() > MAX_MEMBERS) {
      throw CustomerInput.invalid(
          "members", FieldErrorCode.OUT_OF_RANGE, "직원은 " + MAX_MEMBERS + "명까지입니다.");
    }
    Set<Long> allowed = new HashSet<>(staff);
    Map<Long, String> members = new TreeMap<>();
    for (JsonNode item : given) {
      CustomerInput.requireObject(item, Set.of("membershipId", "staffScope"));
      Long id = CustomerInput.requiredLong(item, "membershipId");
      String scope = CustomerInput.requiredEnum(item, "staffScope", StaffScope.class).name();
      if (!allowed.contains(id) || members.put(id, scope) != null) {
        throw CustomerInput.invalid(
            "members", FieldErrorCode.NOT_ALLOWED, "이 사무소의 직원을 한 번씩만 고를 수 있습니다.");
      }
    }
    return new Values(office, members);
  }

  private String json(Values values) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("staffScope", values.staffScope());
    ArrayNode members = node.putArray("members");
    values
        .members()
        .forEach(
            (id, scope) -> members.addObject().put("membershipId", id).put("staffScope", scope));
    return node.toString();
  }

  private static Hidden hiddenCounts(HiddenRow row) {
    return row == null
        ? null
        : new Hidden(
            count(row, Target.CUSTOMER),
            count(row, Target.PROPERTY),
            count(row, Target.CONTRACT),
            count(row, Target.TASK),
            count(row, Target.VISIT));
  }

  private static HiddenCount count(HiddenRow row, Target target) {
    int found = row.counts().get(target);
    return new HiddenCount(Math.min(found, HIDDEN_LIMIT), found > HIDDEN_LIMIT);
  }
}
