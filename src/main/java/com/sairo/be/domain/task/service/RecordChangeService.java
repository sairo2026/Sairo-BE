package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.task.dto.response.RecordChangeResponse;
import com.sairo.be.domain.task.repository.RecordChangeRepository;
import com.sairo.be.domain.task.repository.RecordChangeRepository.ChangeRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.security.scope.RecordScope.Level;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.RecordChangeEvents;
import com.sairo.be.global.support.TimeRules;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class RecordChangeService {

  private static final List<String> TYPES =
      List.of(RecordChangeEvents.CUSTOMER, RecordChangeEvents.PROPERTY);

  private final RecordChangeRepository repository;
  private final CustomerReadRepository customerReadRepository;
  private final MemberDisplayNames displayNames;
  private final RecordScope recordScope;

  public RecordChangeService(
      RecordChangeRepository repository,
      CustomerReadRepository customerReadRepository,
      MemberDisplayNames displayNames,
      RecordScope recordScope) {
    this.repository = repository;
    this.customerReadRepository = customerReadRepository;
    this.displayNames = displayNames;
    this.recordScope = recordScope;
  }

  @Transactional(readOnly = true)
  public RecordChangeResponse changes(
      StaffPrincipal principal, String targetType, Long targetId, String cursor, Integer size) {
    int limit = PageQuery.of(null, size).size();
    String type = WorkInput.type(targetType, TYPES);
    Long before = WorkInput.idCursor(cursor);
    long officeId = principal.officeId();
    if (!repository.exists(officeId, type, targetId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    List<Long> targets = List.of(targetId);
    if (RecordChangeEvents.CUSTOMER.equals(type)) {
      long finalId = customerReadRepository.finalCustomerId(officeId, targetId);
      recordScope.require(principal, Target.CUSTOMER, finalId, Level.VIEW);
      targets = customerReadRepository.mergedSet(officeId, finalId);
    }
    List<ChangeRow> rows = repository.changes(officeId, type, targets, before, limit + 1);
    boolean hasNext = rows.size() > limit;
    List<ChangeRow> page = hasNext ? rows.subList(0, limit) : rows;
    Map<Long, String> names =
        displayNames.names(
            officeId, page.stream().map(ChangeRow::actor).collect(Collectors.toSet()));
    return new RecordChangeResponse(
        page.stream()
            .map(
                row ->
                    new RecordChangeResponse.Item(
                        row.id(),
                        row.fields(),
                        row.actor(),
                        names.get(row.actor()),
                        TimeRules.toDisplayOffset(row.at())))
            .toList(),
        hasNext ? String.valueOf(page.getLast().id()) : null,
        hasNext);
  }
}
