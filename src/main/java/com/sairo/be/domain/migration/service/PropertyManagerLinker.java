package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository.NamedMember;
import com.sairo.be.domain.migration.service.NormalizedRow.RowWarning;
import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class PropertyManagerLinker {
  static final String RECOVERY_MANAGER_REQUIRED = "RECOVERY_MANAGER_REQUIRED";
  static final Set<String> UNRESOLVED =
      Set.of("MANAGER_NOT_FOUND", "MANAGER_AMBIGUOUS", "MANAGER_UNAVAILABLE");

  private record Choice(Long membershipId, String code, String message) {}

  private final ImportSupportJdbcRepository members;
  private final OfficeMembershipLock officeLock;

  public PropertyManagerLinker(
      ImportSupportJdbcRepository members, OfficeMembershipLock officeLock) {
    this.members = members;
    this.officeLock = officeLock;
  }

  public List<NormalizedRow> link(long officeId, List<NormalizedRow> rows) {
    if (rows.stream().noneMatch(row -> name(row) != null)) {
      return rows;
    }
    Map<String, List<NamedMember>> byName = byName(members.findNamedMembers(officeId));
    return rows.stream()
        .map(
            row ->
                name(row) == null || row.hasError()
                    ? row
                    : link(row, byName.getOrDefault(compact(name(row)), List.of())))
        .toList();
  }

  List<NormalizedRow> linkRecovery(long officeId, List<NormalizedRow> rows) {
    var keys =
        rows.stream()
            .filter(row -> !row.hasError())
            .map(PropertyManagerLinker::originalId)
            .filter(java.util.Objects::nonNull)
            .distinct()
            .toList();
    var assignments = members.originalManagers(officeId, keys, false);
    var available = members.findNamedMembers(officeId);
    Map<Long, NamedMember> byId = new HashMap<>();
    available.forEach(member -> byId.put(member.membershipId(), member));
    var byName = byName(available);
    return rows.stream()
        .map(
            row -> {
              String original = name(row);
              if (row.hasError()) return row;
              Long source = originalId(row);
              if (source == null) {
                return row.withIssue(issue("MANAGER_SOURCE_INVALID", "원본 매물 번호를 확인해 주세요."));
              }
              if (assignments.containsKey(source)) {
                return verified(row, byId.get(assignments.get(source)), source);
              }
              if (original == null) return row;
              var found = byName.getOrDefault(compact(original), List.of());
              String reason;
              if (found.isEmpty()) {
                reason = "이 이름의 직원을 찾지 못했습니다.";
              } else if (found.stream().map(NamedMember::userId).distinct().count() > 1) {
                reason = "동명이인이 있습니다.";
              } else if (found.stream().noneMatch(NamedMember::manageable)) {
                reason = "이 직원은 현재 매물을 담당할 수 없습니다.";
              } else {
                reason = "이름만 같고 이 사무소에서 원본 매물의 담당자를 확인할 수 없습니다.";
              }
              return row.withIssue(
                  new RowWarning(
                      RECOVERY_MANAGER_REQUIRED,
                      ImportTargetFields.PROPERTY_MANAGER_NAME,
                      reason + " 자동 연결하지 않습니다. 반입할 사무소의 담당자를 직접 지정해 주세요.",
                      Severity.WARNING));
            })
        .toList();
  }

  private static Long originalId(NormalizedRow row) {
    if (row.displaySourceId() == null) return null;
    try {
      long id = Long.parseLong(row.displaySourceId());
      return id > 0 && Long.toString(id).equals(row.displaySourceId()) ? id : null;
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  private static NormalizedRow verified(NormalizedRow row, NamedMember member, Long source) {
    if (member == null
        || !member.manageable()
        || name(row) == null
        || !compact(member.name()).equals(compact(name(row)))) {
      return row.withIssue(issue("MANAGER_SOURCE_MISMATCH", "원본 매물의 담당자 이름이나 담당 가능 여부가 달라졌습니다."));
    }
    return row.withManager(member.membershipId(), source);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void requireRecoveryChoice(long officeId, NormalizedRow row, Long selected) {
    for (RowWarning warning : row.warnings()) {
      if (!RECOVERY_MANAGER_REQUIRED.equals(warning.code())) continue;
      if (selected == null
          || members.lockNamedMembers(officeId).stream()
              .noneMatch(member -> member.manageable() && member.membershipId() == selected)) {
        throw new ImportRowRejectedException(warning.code() + " " + warning.message());
      }
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void requireUnchanged(long officeId, NormalizedRow row) {
    if (row.managerMembershipId() == null) {
      return;
    }
    officeLock.lockShared(officeId);
    Long source = row.originalManagerPropertyId();
    if (source != null) {
      var assigned = members.originalManagers(officeId, List.of(source), true).get(source);
      var member =
          members.lockNamedMembers(officeId).stream()
              .filter(m -> m.membershipId() == row.managerMembershipId())
              .findFirst();
      if (!row.managerMembershipId().equals(assigned)
          || verified(row, member.orElse(null), source).hasError()) {
        throw new ImportRowRejectedException("MANAGER_CHANGED 처리 중 원본 담당자 정보가 바뀌었습니다.");
      }
      return;
    }
    Choice again =
        choose(
            byName(members.lockNamedMembers(officeId)).getOrDefault(compact(name(row)), List.of()));
    if (again.membershipId() == null) {
      throw new ImportRowRejectedException(
          row.withIssue(issue(again.code(), again.message())).errorSummary());
    }
    if (!row.managerMembershipId().equals(again.membershipId())) {
      throw new ImportRowRejectedException(
          row.withIssue(issue("MANAGER_CHANGED", "처리하는 사이 이 이름의 담당자가 바뀌어 저장하지 않았습니다."))
              .errorSummary());
    }
  }

  private Map<String, List<NamedMember>> byName(List<NamedMember> found) {
    Map<String, List<NamedMember>> byName = new HashMap<>();
    for (NamedMember member : found) {
      byName.computeIfAbsent(compact(member.name()), key -> new ArrayList<>()).add(member);
    }
    return byName;
  }

  private static NormalizedRow link(NormalizedRow row, List<NamedMember> found) {
    Choice choice = choose(found);
    return choice.membershipId() == null
        ? ImportRowNormalizer.withoutManager(row, name(row), choice.code(), choice.message())
        : row.withManager(choice.membershipId());
  }

  private static Choice choose(List<NamedMember> found) {
    if (found.isEmpty()) {
      return new Choice(null, "MANAGER_NOT_FOUND", "이 이름의 직원을 찾지 못했습니다.");
    }
    if (found.stream().map(NamedMember::userId).distinct().count() > 1) {
      return new Choice(null, "MANAGER_AMBIGUOUS", "이름이 같은 직원이 둘 이상이라 한 사람으로 정할 수 없습니다.");
    }
    return found.stream()
        .filter(NamedMember::manageable)
        .findFirst()
        .map(member -> new Choice(member.membershipId(), null, null))
        .orElseGet(() -> new Choice(null, "MANAGER_UNAVAILABLE", "지금 매물을 담당할 수 없는 직원입니다."));
  }

  private static String name(NormalizedRow row) {
    return row.values().get(ImportTargetFields.PROPERTY_MANAGER_NAME) instanceof String name
        ? name
        : null;
  }

  static String compact(String name) {
    return name.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
  }

  private static RowWarning issue(String code, String message) {
    return new RowWarning(code, ImportTargetFields.PROPERTY_MANAGER_NAME, message, Severity.ERROR);
  }
}
