package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.dto.response.ContractChecklistResponses.Checklist;
import com.sairo.be.domain.contract.dto.response.ContractChecklistResponses.Item;
import com.sairo.be.domain.contract.dto.response.ContractChecklistResponses.Setting;
import com.sairo.be.domain.contract.dto.response.ContractChecklistResponses.SettingItem;
import com.sairo.be.domain.contract.dto.response.ContractChecklistResponses.StatutoryDeadline;
import com.sairo.be.domain.contract.entity.ContractChecklistKind;
import com.sairo.be.domain.contract.entity.ContractChecklistStatus;
import com.sairo.be.domain.contract.entity.ContractRow;
import com.sairo.be.domain.contract.entity.ContractStatus;
import com.sairo.be.domain.contract.repository.ContractChecklistRepository;
import com.sairo.be.domain.contract.repository.ContractChecklistRepository.CheckRow;
import com.sairo.be.domain.contract.repository.ContractRepository;
import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ContractChecklistService {

  private static final CheckRow UNTOUCHED =
      new CheckRow(ContractChecklistStatus.OPEN, 1L, null, null);
  private static final Set<ContractStatus> EDITABLE =
      Set.of(ContractStatus.SIGNED, ContractStatus.ENDED, ContractStatus.TERMINATED);

  private final ContractChecklistRepository repository;
  private final ContractRepository contracts;
  private final ContractSupport support;
  private final boolean enabled;

  public ContractChecklistService(
      ContractChecklistRepository repository,
      ContractRepository contracts,
      ContractSupport support,
      @Value("${sairo.contract.checklist-enabled:false}") boolean enabled) {
    this.repository = repository;
    this.contracts = contracts;
    this.support = support;
    this.enabled = enabled;
  }

  @Transactional(readOnly = true)
  public Setting setting(StaffPrincipal principal) {
    return setting(principal.officeId());
  }

  @Transactional
  public Setting updateSetting(StaffPrincipal principal, JsonNode body) {
    requireEnabled();
    CustomerInput.requireObject(body, Set.of("activeKinds"));
    Set<ContractChecklistKind> requested = parseKinds(body.get("activeKinds"));
    Instant now = support.now();
    for (ContractChecklistKind kind : ContractChecklistKind.values()) {
      repository.saveSetting(
          principal.officeId(), kind, requested.contains(kind), principal.membershipId(), now);
    }
    return setting(principal.officeId());
  }

  @Transactional(readOnly = true)
  public Checklist checklist(StaffPrincipal principal, Long contractId) {
    ContractRow contract =
        contracts
            .find(principal.officeId(), contractId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return checklist(contract, activeKinds(principal.officeId()));
  }

  @Transactional
  public Checklist record(
      StaffPrincipal principal,
      Long contractId,
      String kindValue,
      long expectedVersion,
      JsonNode body) {
    requireEnabled();
    ContractRow contract = support.lock(principal.officeId(), contractId);
    Set<ContractChecklistKind> active = activeKinds(principal.officeId());
    ContractChecklistKind kind =
        kindOf(kindValue)
            .filter(active::contains)
            .orElseThrow(
                () ->
                    CustomerInput.invalid(
                        "kind", FieldErrorCode.NOT_ALLOWED, "사무소에서 쓰는 확인 항목이 아닙니다."));
    CustomerInput.requireObject(body, Set.of("status"));
    ContractChecklistStatus status =
        CustomerInput.requiredEnum(body, "status", ContractChecklistStatus.class);
    if (!editable(contract)) {
      throw new BusinessException(ErrorCode.CONTRACT_ACTION_NOT_ALLOWED);
    }
    CheckRow current = repository.current(contractId).getOrDefault(kind, UNTOUCHED);
    if (current.status() != status) {
      if (current.version() != expectedVersion) {
        throw BusinessException.versionConflict(current.version());
      }
      repository.insert(
          principal.officeId(),
          contractId,
          kind,
          status,
          current.version() + 1,
          principal.membershipId(),
          support.now());
    }
    return checklist(contract, active);
  }

  private Setting setting(Long officeId) {
    Set<ContractChecklistKind> active = activeKinds(officeId);
    return new Setting(
        enabled,
        Arrays.stream(ContractChecklistKind.values())
            .map(kind -> new SettingItem(kind.name(), active.contains(kind)))
            .toList(),
        StatutoryDeadline.notProvided());
  }

  private Checklist checklist(ContractRow contract, Set<ContractChecklistKind> active) {
    Map<ContractChecklistKind, CheckRow> rows =
        active.isEmpty() ? Map.of() : repository.current(contract.id());
    List<Item> items =
        active.stream()
            .map(
                kind -> {
                  CheckRow row = rows.getOrDefault(kind, UNTOUCHED);
                  return new Item(
                      kind.name(),
                      row.status().name(),
                      row.version(),
                      TimeRules.toDisplayOffset(row.recordedAt()),
                      row.recordedByName());
                })
            .toList();
    return new Checklist(
        enabled,
        contract.id(),
        enabled && editable(contract),
        items,
        StatutoryDeadline.notProvided());
  }

  private Set<ContractChecklistKind> activeKinds(Long officeId) {
    return enabled ? repository.activeKinds(officeId) : EnumSet.noneOf(ContractChecklistKind.class);
  }

  private void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private static boolean editable(ContractRow contract) {
    return EDITABLE.contains(contract.contractStatus()) && contract.duplicateExcludedAt() == null;
  }

  private static Optional<ContractChecklistKind> kindOf(String value) {
    return Arrays.stream(ContractChecklistKind.values())
        .filter(kind -> kind.name().equals(value))
        .findFirst();
  }

  private static Set<ContractChecklistKind> parseKinds(JsonNode node) {
    if (node == null || node.isNull()) {
      throw CustomerInput.invalid("activeKinds", FieldErrorCode.REQUIRED, "필수 항목입니다.");
    }
    if (!node.isArray()) {
      throw CustomerInput.invalid("activeKinds", FieldErrorCode.TYPE_MISMATCH, "배열이어야 합니다.");
    }
    Set<ContractChecklistKind> kinds = EnumSet.noneOf(ContractChecklistKind.class);
    for (JsonNode item : node) {
      ContractChecklistKind kind =
          kindOf(item.isString() ? item.asString() : null)
              .orElseThrow(
                  () ->
                      CustomerInput.invalid(
                          "activeKinds", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 확인 항목입니다."));
      if (!kinds.add(kind)) {
        throw CustomerInput.invalid(
            "activeKinds", FieldErrorCode.INVALID_VALUE, "중복된 확인 항목이 있습니다.");
      }
    }
    return kinds;
  }
}
