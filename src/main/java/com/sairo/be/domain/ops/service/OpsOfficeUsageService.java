package com.sairo.be.domain.ops.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.ops.dto.response.OpsOfficeUsageResponses.OfficeUsageItem;
import com.sairo.be.domain.ops.dto.response.OpsOfficeUsageResponses.OfficeUsageResponse;
import com.sairo.be.domain.ops.repository.OfficeUsageRepository;
import com.sairo.be.domain.ops.repository.OfficeUsageRepository.OfficeName;
import com.sairo.be.domain.ops.repository.OfficeUsageRepository.StoredCounts;
import com.sairo.be.domain.ops.repository.OfficeUsageStore;
import com.sairo.be.domain.ops.repository.OfficeUsageStore.Measured;
import com.sairo.be.domain.ops.service.OfficeUsageLevels.Kind;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.PrincipalSessions;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class OpsOfficeUsageService {

  public static final Duration ACTIVE_WINDOW = Duration.ofMinutes(10);
  static final int ACTIVE_CHECK_OFFICES = 50;

  private record Usage(long officeId, Instant countedAt, List<OfficeUsageItem> items) {

    boolean warning() {
      return items.stream().anyMatch(item -> item.level().warns());
    }
  }

  private final OfficeUsageSettings settings;
  private final OfficeUsageRepository repository;
  private final OfficeUsageStore store;
  private final PrincipalSessions sessions;
  private final Clock clock;

  public OpsOfficeUsageService(
      OfficeUsageSettings settings,
      OfficeUsageRepository repository,
      OfficeUsageStore store,
      PrincipalSessions sessions,
      Clock clock) {
    this.settings = settings;
    this.repository = repository;
    this.store = store;
    this.sessions = sessions;
    this.clock = clock;
  }

  public OfficeUsageResponse office(long officeId) {
    settings.requireEnabled();
    OfficeName office =
        repository
            .office(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return response(
        office, usage(officeId, store.find(officeId).orElse(null), activeUsers(officeId)));
  }

  public PageResponse<OfficeUsageResponse> offices(boolean warningOnly, PageQuery page) {
    settings.requireEnabled();
    Map<Long, Measured> measured = store.all();
    Map<Long, Long> active = activeUsersNearLimit();
    Set<Long> officeIds = new HashSet<>(measured.keySet());
    officeIds.addAll(active.keySet());
    List<Usage> usages =
        officeIds.stream()
            .map(id -> usage(id, measured.get(id), active.get(id)))
            .filter(usage -> !warningOnly || usage.warning())
            .sorted(
                Comparator.comparingDouble((Usage usage) -> -highestRatio(usage))
                    .thenComparing(Usage::officeId, Comparator.reverseOrder()))
            .toList();
    List<Usage> shown =
        usages.stream().skip((long) page.page() * page.size()).limit(page.size()).toList();
    Map<Long, OfficeName> names =
        repository.offices(shown.stream().map(Usage::officeId).toList()).stream()
            .collect(Collectors.toMap(OfficeName::id, Function.identity()));
    List<OfficeUsageResponse> items =
        shown.stream()
            .filter(usage -> names.containsKey(usage.officeId()))
            .map(usage -> response(names.get(usage.officeId()), usage))
            .toList();
    return PageResponse.of(items, page.page(), page.size(), usages.size());
  }

  private Map<Long, Long> activeUsersNearLimit() {
    Long warnFrom = settings.levels().warnFrom(Kind.ACTIVE_USER);
    if (warnFrom == null) {
      return Map.of();
    }
    Map<Long, Long> result = new HashMap<>();
    for (long officeId : repository.officesWithMembers(warnFrom, ACTIVE_CHECK_OFFICES)) {
      result.put(officeId, activeUsers(officeId));
    }
    return result;
  }

  private long activeUsers(long officeId) {
    Instant since = clock.instant().minus(ACTIVE_WINDOW);
    return repository.approvedUserIds(officeId).stream()
        .filter(userId -> sessions.memberActiveSince(userId, officeId, since))
        .count();
  }

  private Usage usage(long officeId, Measured measured, Long activeUsers) {
    StoredCounts counts = measured == null ? null : measured.counts();
    return new Usage(
        officeId,
        measured == null ? null : measured.measuredAt(),
        List.of(
            item(
                Kind.CUSTOMER,
                counts == null ? null : counts.customers(),
                counts == null ? null : counts.archivedCustomers()),
            item(
                Kind.PROPERTY,
                counts == null ? null : counts.properties(),
                counts == null ? null : counts.archivedProperties()),
            item(Kind.TASK, counts == null ? null : counts.tasks(), null),
            item(Kind.CONTRACT, counts == null ? null : counts.contracts(), null),
            item(Kind.ACTIVE_USER, activeUsers, null)));
  }

  private OfficeUsageItem item(Kind kind, Long used, Long archived) {
    OfficeUsageLevels levels = settings.levels();
    return new OfficeUsageItem(kind, used, archived, levels.limit(kind), levels.level(kind, used));
  }

  private double highestRatio(Usage usage) {
    return usage.items().stream()
        .mapToDouble(item -> settings.levels().ratio(item.kind(), item.used()))
        .max()
        .orElse(0);
  }

  private static OfficeUsageResponse response(OfficeName office, Usage usage) {
    return new OfficeUsageResponse(
        office.id(),
        office.name(),
        office.internalTest(),
        toDisplayOffset(usage.countedAt()),
        usage.warning(),
        usage.items());
  }
}
