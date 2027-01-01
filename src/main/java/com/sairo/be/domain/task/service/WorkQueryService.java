package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.task.dto.response.WorkResponses.CustomerBrief;
import com.sairo.be.domain.task.dto.response.WorkResponses.EditItem;
import com.sairo.be.domain.task.dto.response.WorkResponses.LookupItem;
import com.sairo.be.domain.task.dto.response.WorkResponses.LookupResult;
import com.sairo.be.domain.task.dto.response.WorkResponses.SharedMember;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.domain.task.repository.WorkRepository.CustomerRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WorkAssignmentEvents.Attribution;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class WorkQueryService {

  private static final int NAME_QUERY_LIMIT = 100;

  private final WorkRepository repository;
  private final MemberDisplayNames displayNames;
  private final RecordScope recordScope;

  public WorkQueryService(
      WorkRepository repository, MemberDisplayNames displayNames, RecordScope recordScope) {
    this.repository = repository;
    this.displayNames = displayNames;
    this.recordScope = recordScope;
  }

  @Transactional(readOnly = true)
  public LookupResult lookup(StaffPrincipal principal, String rawType, String rawIds) {
    String type = WorkInput.type(rawType);
    List<Long> asked = parseIds(rawIds);
    Set<Long> visible = recordScope.visible(principal, Target.valueOf(type), asked);
    List<Long> ids = asked.stream().filter(visible::contains).toList();
    long officeId = principal.officeId();
    Long sharedViewer = principal.role() == StaffRole.OWNER ? null : principal.membershipId();
    Map<Long, Long> assignees = repository.assignees(officeId, type, ids, sharedViewer);
    Map<Long, Attribution> latest =
        repository.latestAssignments(officeId, type, assignees.keySet());
    Map<Long, List<Long>> shares = repository.sharesOf(officeId, type, assignees.keySet());
    Map<Long, Set<Long>> editors = repository.shareEditors(officeId, type, shares.keySet());
    Set<Long> memberIds = new HashSet<>();
    assignees.forEach(
        (id, assignee) -> {
          memberIds.add(assignee);
          Attribution a = valid(latest.get(id), assignee);
          if (a != null) {
            memberIds.add(a.actorMembershipId());
            memberIds.add(a.originMembershipId());
          }
          memberIds.addAll(shares.getOrDefault(id, List.of()));
        });
    Map<Long, String> names = displayNames.names(officeId, memberIds);
    List<LookupItem> items = new ArrayList<>();
    for (Long id : ids) {
      if (!assignees.containsKey(id)) {
        continue;
      }
      Long assignee = assignees.get(id);
      Attribution a = valid(latest.get(id), assignee);
      Long origin =
          a == null || a.originMembershipId() == null || a.originMembershipId().equals(assignee)
              ? null
              : a.originMembershipId();
      List<Long> shared = shares.getOrDefault(id, List.of());
      items.add(
          new LookupItem(
              type,
              id,
              assignee,
              names.get(assignee),
              a == null ? null : a.actorMembershipId(),
              a == null ? null : names.get(a.actorMembershipId()),
              a == null ? null : TimeRules.toDisplayOffset(a.createdAt()),
              a == null ? null : a.action(),
              origin,
              origin == null ? null : names.get(origin),
              !shared.isEmpty(),
              shared.stream()
                  .map(
                      member ->
                          new SharedMember(
                              member,
                              names.get(member),
                              editors.getOrDefault(id, Set.of()).contains(member)))
                  .toList()));
    }
    return new LookupResult(items);
  }

  @Transactional(readOnly = true)
  public PageResponse<CustomerBrief> customers(
      StaffPrincipal principal, Long manager, Long sharedWith, String rawQuery, PageQuery page) {
    long officeId = principal.officeId();
    String q = rawQuery == null || rawQuery.isBlank() ? null : rawQuery.strip();
    if (q != null && q.length() > NAME_QUERY_LIMIT) {
      throw CustomerInput.invalid("q", FieldErrorCode.OUT_OF_RANGE, "검색어는 100자 이하여야 합니다.");
    }
    Long visibleTo = recordScope.member(principal);
    long total = repository.countCustomers(officeId, manager, sharedWith, q, visibleTo);
    List<CustomerRow> rows =
        repository.customers(
            officeId,
            manager,
            sharedWith,
            q,
            page.size(),
            (long) page.page() * page.size(),
            visibleTo);
    Map<Long, String> names =
        displayNames.names(
            officeId,
            new LinkedHashSet<>(rows.stream().map(CustomerRow::managingMembershipId).toList()));
    List<CustomerBrief> items =
        rows.stream()
            .map(
                row ->
                    new CustomerBrief(
                        row.id(),
                        row.name(),
                        row.managingMembershipId(),
                        names.get(row.managingMembershipId()),
                        row.version(),
                        TimeRules.toDisplayOffset(row.updatedAt())))
            .toList();
    return PageResponse.of(items, page.page(), page.size(), total);
  }

  @Transactional(readOnly = true)
  public PageResponse<EditItem> edits(
      StaffPrincipal principal, String rawType, Long id, PageQuery page) {
    String type = WorkInput.type(rawType);
    if ("TASK".equals(type)) {
      throw CustomerInput.invalid("targetType", FieldErrorCode.NOT_ALLOWED, "고객·매물만 조회할 수 있습니다.");
    }
    long office = principal.officeId();
    repository
        .member(office, principal.membershipId())
        .filter(member -> member.approved() && "OWNER".equals(member.role()))
        .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
    if (!repository.assignees(office, type, List.of(id), null).containsKey(id)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    long total = repository.countEdits(office, type, id);
    var items =
        repository.edits(office, type, id, page.size(), (long) page.page() * page.size()).stream()
            .map(
                edit ->
                    new EditItem(
                        edit.version(),
                        edit.actor(),
                        TimeRules.toDisplayOffset(edit.at()),
                        edit.fields()))
            .toList();
    return PageResponse.of(items, page.page(), page.size(), total);
  }

  private static Attribution valid(Attribution attribution, Long assignee) {
    return attribution != null && assignee != null && assignee.equals(attribution.toMembershipId())
        ? attribution
        : null;
  }

  private static List<Long> parseIds(String raw) {
    Set<Long> ids = new LinkedHashSet<>();
    try {
      if (raw != null && !raw.isBlank()) {
        for (String part : raw.split(",", -1)) {
          ids.add(Long.parseLong(part.strip()));
        }
      }
    } catch (NumberFormatException e) {
      ids.clear();
      ids.add(-1L);
    }
    if (ids.isEmpty() || ids.contains(-1L) || ids.size() > WorkInput.ITEM_LIMIT) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  "ids",
                  FieldErrorCode.OUT_OF_RANGE,
                  "쉼표로 구분한 번호를 1개 이상 " + WorkInput.ITEM_LIMIT + "개 이하로 보내 주세요.")));
    }
    return List.copyOf(ids);
  }
}
