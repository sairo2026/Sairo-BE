package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository.NamedMember;
import com.sairo.be.domain.migration.service.NormalizedRow.RowWarning;
import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class PropertyManagerLinker {

  private final ImportSupportJdbcRepository members;

  public PropertyManagerLinker(ImportSupportJdbcRepository members) {
    this.members = members;
  }

  public List<NormalizedRow> link(long officeId, List<NormalizedRow> rows) {
    if (rows.stream().noneMatch(row -> name(row) != null)) {
      return rows;
    }
    Map<String, List<NamedMember>> byName = new HashMap<>();
    for (NamedMember member : members.findNamedMembers(officeId)) {
      byName.computeIfAbsent(compact(member.name()), key -> new ArrayList<>()).add(member);
    }
    return rows.stream()
        .map(
            row ->
                name(row) == null || row.hasError()
                    ? row
                    : link(row, byName.getOrDefault(compact(name(row)), List.of())))
        .toList();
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
