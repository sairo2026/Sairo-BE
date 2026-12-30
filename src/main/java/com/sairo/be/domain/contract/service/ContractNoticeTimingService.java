package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.dto.response.ContractNoticeTimingResponse;
import com.sairo.be.domain.contract.dto.response.ContractNoticeTimingResponse.StatutoryDeadline;
import com.sairo.be.domain.contract.dto.response.ContractNoticeTimingResponse.TimingItem;
import com.sairo.be.domain.contract.entity.ContractNoticeKind;
import com.sairo.be.domain.contract.repository.ContractExpiryNoticeRepository;
import com.sairo.be.domain.contract.repository.ContractNoticeTimingRepository;
import com.sairo.be.domain.contract.repository.ContractNoticeTimingRepository.TimingRow;
import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ContractNoticeTimingService {

  private static final String CONVENIENCE = "CONVENIENCE";
  private static final List<StatutoryDeadline> STATUTORY =
      List.of(new StatutoryDeadline("LEASE_RENEWAL_NOTICE", "STATUTORY", false, false, null));

  private final ContractNoticeTimings timings;
  private final ContractNoticeTimingRepository repository;
  private final ContractExpiryNoticeRepository expiryRepository;
  private final ContractSupport support;

  public ContractNoticeTimingService(
      ContractNoticeTimings timings,
      ContractNoticeTimingRepository repository,
      ContractExpiryNoticeRepository expiryRepository,
      ContractSupport support) {
    this.timings = timings;
    this.repository = repository;
    this.expiryRepository = expiryRepository;
    this.support = support;
  }

  @Transactional(readOnly = true)
  public ContractNoticeTimingResponse get(StaffPrincipal principal) {
    return response(principal.officeId());
  }

  @Transactional
  public ContractNoticeTimingResponse update(
      StaffPrincipal principal, String kindValue, JsonNode body) {
    timings.requireEnabled();
    ContractNoticeKind kind =
        Arrays.stream(ContractNoticeKind.values())
            .filter(value -> value.name().equals(kindValue))
            .findFirst()
            .orElseThrow(
                () ->
                    CustomerInput.invalid(
                        "kind", FieldErrorCode.NOT_ALLOWED, "시점을 바꿀 수 있는 알림이 아닙니다."));
    CustomerInput.requireObject(body, Set.of("leadDays"));
    JsonNode node = body.get("leadDays");
    if (node == null) {
      throw CustomerInput.invalid("leadDays", FieldErrorCode.REQUIRED, "필수 항목입니다.");
    }
    List<Integer> days = node.isNull() ? null : parse(kind, node);
    if (kind == ContractNoticeKind.LEASE_EXPIRY) {
      replaceLeaseExpiry(principal, days);
    } else {
      TimingRow stored = rows(principal.officeId()).get(kind);
      record(principal, kind, stored == null ? null : stored.leadDays(), days, stored, days);
    }
    return response(principal.officeId());
  }

  @Transactional
  public void replaceLeaseExpiry(StaffPrincipal principal, List<Integer> days) {
    if (!timings.enabled()) {
      expiryRepository.replaceLeadDays(principal.officeId(), days);
      return;
    }
    List<Integer> before = expiryRepository.findLeadDays(principal.officeId());
    if (!Objects.equals(descending(before), descending(days))) {
      expiryRepository.replaceLeadDays(principal.officeId(), days);
    }
    record(
        principal,
        ContractNoticeKind.LEASE_EXPIRY,
        before,
        days,
        rows(principal.officeId()).get(ContractNoticeKind.LEASE_EXPIRY),
        null);
  }

  private void record(
      StaffPrincipal principal,
      ContractNoticeKind kind,
      List<Integer> before,
      List<Integer> after,
      TimingRow stored,
      List<Integer> storedDays) {
    boolean moved = !effective(kind, before).equals(effective(kind, after));
    if (!moved && (stored == null || Objects.equals(descending(before), descending(after)))) {
      return;
    }
    Instant changedAt = moved ? support.now() : stored.changedAt();
    repository.save(principal.officeId(), kind, storedDays, changedAt, principal.membershipId());
  }

  private ContractNoticeTimingResponse response(Long officeId) {
    Map<ContractNoticeKind, TimingRow> rows = timings.enabled() ? rows(officeId) : Map.of();
    List<TimingItem> items = new ArrayList<>();
    for (ContractNoticeKind kind : ContractNoticeKind.values()) {
      TimingRow row = rows.get(kind);
      List<Integer> stored =
          kind == ContractNoticeKind.LEASE_EXPIRY
              ? expiryRepository.findLeadDays(officeId)
              : row == null ? null : row.leadDays();
      List<Integer> days = effective(kind, stored);
      items.add(
          new TimingItem(
              kind.name(),
              CONVENIENCE,
              days,
              kind.defaultLeadDays(),
              stored != null,
              !days.isEmpty()
                  && (kind == ContractNoticeKind.LEASE_EXPIRY || support.extendedFollowups()),
              kind.minItems(),
              ContractNoticeKind.MAX_ITEMS,
              kind.maxLeadDays(),
              row == null ? null : TimeRules.toDisplayOffset(row.changedAt())));
    }
    return new ContractNoticeTimingResponse(timings.enabled(), items, STATUTORY);
  }

  private Map<ContractNoticeKind, TimingRow> rows(Long officeId) {
    Map<ContractNoticeKind, TimingRow> rows = new EnumMap<>(ContractNoticeKind.class);
    repository.findByOffice(officeId).forEach(row -> rows.put(row.kind(), row));
    return rows;
  }

  private static List<Integer> effective(ContractNoticeKind kind, List<Integer> stored) {
    return stored == null ? kind.defaultLeadDays() : descending(stored);
  }

  private static List<Integer> descending(List<Integer> days) {
    return days == null ? null : days.stream().sorted(Comparator.reverseOrder()).toList();
  }

  private static List<Integer> parse(ContractNoticeKind kind, JsonNode node) {
    if (!node.isArray()
        || node.size() < kind.minItems()
        || node.size() > ContractNoticeKind.MAX_ITEMS) {
      throw CustomerInput.invalid(
          "leadDays",
          FieldErrorCode.OUT_OF_RANGE,
          kind.minItems() + "개 이상 " + ContractNoticeKind.MAX_ITEMS + "개 이하의 일수 배열이어야 합니다.");
    }
    TreeSet<Integer> unique = new TreeSet<>(Comparator.reverseOrder());
    for (JsonNode item : node) {
      if (!item.isIntegralNumber() || !item.canConvertToInt()) {
        throw CustomerInput.invalid("leadDays", FieldErrorCode.INVALID_VALUE, "정수여야 합니다.");
      }
      int value = item.intValue();
      if (value < 1 || value > kind.maxLeadDays()) {
        throw CustomerInput.invalid(
            "leadDays", FieldErrorCode.OUT_OF_RANGE, "1일 이상 " + kind.maxLeadDays() + "일 이하여야 합니다.");
      }
      if (!unique.add(value)) {
        throw CustomerInput.invalid("leadDays", FieldErrorCode.INVALID_VALUE, "중복된 일수가 있습니다.");
      }
    }
    return List.copyOf(unique);
  }
}
