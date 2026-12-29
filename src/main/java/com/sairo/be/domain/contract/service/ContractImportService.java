package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.entity.ContractRow;
import com.sairo.be.domain.contract.entity.ContractStatus;
import com.sairo.be.domain.contract.entity.ContractValues;
import com.sairo.be.domain.contract.entity.PartySide;
import com.sairo.be.domain.contract.repository.ContractImportRepository;
import com.sairo.be.domain.contract.repository.ContractRepository;
import com.sairo.be.domain.contract.repository.ContractRepository.PropertyRef;
import com.sairo.be.domain.contract.service.ContractInput.Parsed;
import com.sairo.be.global.security.principal.StaffPrincipal;
import com.sairo.be.global.support.ImportedRecordState;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ContractImportService {

  public record Existing(
      long contractId, long propertyId, LocalDate signedDate, String dealType, String buyerName) {}

  private final ContractRepository contracts;
  private final ContractImportRepository importRepository;
  private final ContractSupport support;

  public ContractImportService(
      ContractRepository contracts,
      ContractImportRepository importRepository,
      ContractSupport support) {
    this.contracts = contracts;
    this.importRepository = importRepository;
    this.support = support;
  }

  @Transactional
  public long create(StaffPrincipal principal, Long propertyId, JsonNode body, LocalDate endedOn) {
    Instant now = support.now();
    LocalDate today = ContractSupport.today(now);
    Parsed parsed = ContractInput.full(body);
    ContractValues values = parsed.values();
    PropertyRef property = support.lockProperty(principal.officeId(), propertyId);
    ContractInput.requireSignable(
        values,
        property.address(),
        parsed.sellers() == null ? 0 : parsed.sellers().size(),
        parsed.buyers() == null ? 0 : parsed.buyers().size(),
        today);
    support.requireManager(principal.officeId(), values.managingMembershipId());
    if (endedOn == null) {
      support.requireNoConflict(property.id(), null, values);
    }
    Long id =
        contracts.insert(
            principal.officeId(),
            property.id(),
            null,
            values,
            endedOn == null ? ContractStatus.SIGNED : ContractStatus.ENDED,
            ContractSupport.leaseStatus(values, today),
            ContractCommandService.firstParties(parsed),
            now);
    support.insertParties(
        principal.officeId(), id, PartySide.SELLER_LANDLORD, parsed.sellers(), now);
    support.insertParties(principal.officeId(), id, PartySide.BUYER_TENANT, parsed.buyers(), now);
    contracts.refreshPartySnapshot(id);
    importRepository.markImported(id);
    ContractRow row = contracts.find(principal.officeId(), id).orElseThrow();
    support.recordImported(
        row, endedAt(values.signedDate(), endedOn, today), principal.membershipId(), now);
    return id;
  }

  @Transactional(readOnly = true)
  public List<Existing> findExisting(long officeId, Collection<Long> propertyIds) {
    return importRepository.findExisting(officeId, propertyIds).stream()
        .map(
            row ->
                new Existing(
                    row.contractId(),
                    row.propertyId(),
                    row.signedDate(),
                    row.dealType(),
                    row.buyerName()))
        .toList();
  }

  @Transactional(readOnly = true)
  public ImportedRecordState inspect(long officeId, long contractId) {
    return importRepository.inspect(officeId, contractId);
  }

  @Transactional
  public void remove(long officeId, long contractId) {
    ContractRow row = contracts.find(officeId, contractId).orElseThrow();
    List<Instant> times = support.recordedTimes(row);
    importRepository.remove(contractId);
    support.recalculate(officeId, times);
  }

  private static Instant endedAt(LocalDate signed, LocalDate endedOn, LocalDate today) {
    if (endedOn == null) {
      return null;
    }
    LocalDate day = endedOn.isAfter(today) ? today : endedOn;
    return TimeRules.startOfDisplayDay(day.isBefore(signed) ? signed : day);
  }
}
