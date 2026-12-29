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
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class PropertyManagerLinker {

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

  @Transactional(propagation = Propagation.MANDATORY)
  public void requireUnchanged(long officeId, NormalizedRow row) {
    if (row.managerMembershipId() == null) {
      return;
    }
    officeLock.lockShared(officeId);
    NormalizedRow again =
        link(
            row,
            byName(members.lockNamedMembers(officeId)).getOrDefault(compact(name(row)), List.of()));
    if (again.hasError()) {
      throw new ImportRowRejectedException(again.errorSummary());
    }
    if (!row.managerMembershipId().equals(again.managerMembershipId())) {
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
    if (found.isEmpty()) {
      return row.withIssue(issue("MANAGER_NOT_FOUND", "이 이름의 직원을 찾지 못했습니다."));
    }
    if (found.stream().map(NamedMember::userId).distinct().count() > 1) {
      return row.withIssue(issue("MANAGER_AMBIGUOUS", "이름이 같은 직원이 둘 이상이라 한 사람으로 정할 수 없습니다."));
    }
    return found.stream()
        .filter(NamedMember::manageable)
        .findFirst()
        .map(member -> row.withManager(member.membershipId()))
        .orElseGet(() -> row.withIssue(issue("MANAGER_UNAVAILABLE", "지금 매물을 담당할 수 없는 직원입니다.")));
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
