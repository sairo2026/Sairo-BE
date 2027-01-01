package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.CustomerDetailResponse;
import com.sairo.be.domain.customer.dto.response.DemandConditionResponse;
import com.sairo.be.domain.customer.entity.Customer;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WithdrawnMemberDisplay;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class CustomerDetailAssembler {

  private static final Set<String> OPEN_CONTRACT_STATUSES = Set.of("DRAFT", "SIGNED");

  private final CustomerReadRepository readRepository;
  private final RecordScope recordScope;
  private final Clock clock;
  private final DemandEndPolicy endPolicy;

  public CustomerDetailAssembler(
      CustomerReadRepository readRepository,
      RecordScope recordScope,
      Clock clock,
      DemandEndPolicy endPolicy) {
    this.readRepository = readRepository;
    this.recordScope = recordScope;
    this.clock = clock;
    this.endPolicy = endPolicy;
  }

  public CustomerDetailResponse assemble(StaffPrincipal principal, Customer customer) {
    long id = customer.getId();
    boolean merged = readRepository.isMerged(id);
    Long mergedInto = merged ? readRepository.finalCustomerId(customer.getOfficeId(), id) : null;
    List<Long> ids = merged ? List.of() : readRepository.mergedSet(customer.getOfficeId(), id);
    LocalDate today = TimeRules.displayDate(clock.instant());
    List<String> roles = merged ? List.of() : roles(customer);
    boolean deletable = !merged && readRepository.isDeletable(ids);
    List<DemandConditionResponse> conditions = merged ? List.of() : conditions(customer, ids);
    List<CustomerReadRepository.RelatedProperty> related =
        merged ? List.of() : readRepository.findRelatedProperties(ids);
    List<CustomerDetailResponse.RelatedProperty> relatedItems =
        related.stream().map(CustomerDetailAssembler::relatedItem).toList();
    List<CustomerDetailResponse.RelatedProperty> current =
        related.stream()
            .filter(row -> !"INTEREST".equals(row.role()) && row.confirmed())
            .filter(row -> !row.startDate().isAfter(today))
            .filter(row -> row.endDate() == null || !row.endDate().isBefore(today))
            .map(CustomerDetailAssembler::relatedItem)
            .toList();
    List<CustomerDetailResponse.ContractItem> upcoming = new ArrayList<>();
    List<CustomerDetailResponse.ContractItem> past = new ArrayList<>();
    if (!merged) {
      for (CustomerReadRepository.ContractRow row :
          readRepository.findContracts(customer.getOfficeId(), ids)) {
        CustomerDetailResponse.ContractItem item = contractItem(row);
        boolean open =
            OPEN_CONTRACT_STATUSES.contains(row.contractStatus())
                && (row.leaseEndDate() == null || !row.leaseEndDate().isBefore(today));
        (open ? upcoming : past).add(item);
      }
    }
    List<CustomerDetailResponse.ConsultationItem> consultations =
        merged
            ? List.of()
            : readRepository.findConsultations(ids).stream()
                .map(
                    row ->
                        new CustomerDetailResponse.ConsultationItem(
                            row.consultationId(),
                            row.consultationType(),
                            TimeRules.toDisplayOffset(row.occurredAt()),
                            row.content(),
                            row.authorMembershipId(),
                            WithdrawnMemberDisplay.name(
                                row.authorWithdrawn(), row.authorName(), row.authorAliasNo()),
                            row.revisionCount()))
                .toList();
    List<CustomerDetailResponse.VisitItem> visits =
        merged
            ? List.of()
            : recordScope
                .readable(
                    Target.VISIT,
                    readRepository.findVisits(customer.getOfficeId(), ids),
                    CustomerReadRepository.VisitRow::coordinationId)
                .stream()
                .map(
                    row ->
                        new CustomerDetailResponse.VisitItem(
                            row.coordinationId(),
                            row.status(),
                            row.periodStartDate(),
                            row.periodEndDate(),
                            row.candidatePropertyCount()))
                .toList();
    Long sharedViewer = principal.role() == StaffRole.OWNER ? null : principal.membershipId();
    List<CustomerDetailResponse.TaskItem> tasks =
        merged
            ? List.of()
            : readRepository
                .findTasks(
                    customer.getOfficeId(), ids, sharedViewer, recordScope.member(principal))
                .stream()
                .map(
                    row ->
                        new CustomerDetailResponse.TaskItem(
                            row.taskId(), row.title(), row.dueDate(), row.status()))
                .toList();
    CustomerReadRepository.ContactDates contact =
        readRepository
            .findContactDates(
                customer.getOfficeId(), List.of(id), sharedViewer, recordScope.member(principal))
            .get(id);
    String status = merged ? "MERGED" : customer.isArchived() ? "ARCHIVED" : "ACTIVE";
    return new CustomerDetailResponse(
        id,
        customer.getName(),
        customer.isCorporation(),
        customer.getManagingMembershipId(),
        customer.getPhone(),
        customer.getSecondaryPhone(),
        customer.getEmail(),
        customer.getMemo(),
        customer.getDataSource(),
        customer.getProcessingBasis().name(),
        customer.getDataPurpose(),
        customer.getRetentionUntil(),
        TimeRules.toDisplayOffset(customer.getDeletedAt()),
        TimeRules.toDisplayOffset(customer.getCreatedAt()),
        TimeRules.toDisplayOffset(customer.getUpdatedAt()),
        status,
        mergedInto,
        roles,
        deletable,
        conditions,
        relatedItems,
        current,
        upcoming,
        past,
        consultations,
        visits,
        tasks,
        customer.getOfficeId(),
        customer.getVersion(),
        TimeRules.toDisplayOffset(contact.lastContactAt()),
        contact.nextContactOn());
  }

  public List<String> roles(Customer customer) {
    CustomerReadRepository.RoleFlags flags =
        readRepository
            .findRoles(customer.getOfficeId(), List.of(customer.getId()))
            .get(customer.getId());
    return rolesOf(flags);
  }

  public static List<String> rolesOf(CustomerReadRepository.RoleFlags flags) {
    List<String> roles = new ArrayList<>();
    if (flags != null) {
      if (flags.demand()) {
        roles.add("DEMAND");
      }
      if (flags.owner()) {
        roles.add("OWNER");
      }
      if (flags.occupant()) {
        roles.add("OCCUPANT");
      }
    }
    if (roles.isEmpty()) {
      roles.add("OTHER");
    }
    return roles;
  }

  public List<DemandConditionResponse> conditions(Customer customer, List<Long> ids) {
    List<CustomerReadRepository.ConditionRow> rows = readRepository.findConditions(ids);
    List<CustomerReadRepository.RegionRow> regions =
        readRepository.findRegions(
            rows.stream().map(CustomerReadRepository.ConditionRow::conditionId).toList());
    return rows.stream().map(row -> conditionResponse(customer, row, regions)).toList();
  }

  public DemandConditionResponse conditionResponse(
      Customer customer,
      CustomerReadRepository.ConditionRow row,
      List<CustomerReadRepository.RegionRow> regions) {
    return new DemandConditionResponse(
        row.conditionId(),
        row.customerId(),
        row.dealType(),
        row.categoryId(),
        row.priceMin(),
        row.priceMax(),
        row.depositMin(),
        row.depositMax(),
        row.rentMin(),
        row.rentMax(),
        row.areaMin(),
        row.areaMax(),
        row.moveInDate(),
        regions.stream()
            .filter(region -> region.conditionId() == row.conditionId())
            .map(
                region ->
                    new DemandConditionResponse.Region(
                        region.regionId(), region.conditionId(), region.regionName()))
            .toList(),
        TimeRules.toDisplayOffset(row.createdAt()),
        customer.getOfficeId(),
        TimeRules.toDisplayOffset(customer.getUpdatedAt()),
        customer.getVersion(),
        TimeRules.toDisplayOffset(row.endedAt()),
        row.endReason(),
        endPolicy.enabled());
  }

  private static CustomerDetailResponse.RelatedProperty relatedItem(
      CustomerReadRepository.RelatedProperty row) {
    return new CustomerDetailResponse.RelatedProperty(
        row.propertyId(),
        row.propertyName(),
        row.role(),
        row.startDate(),
        row.endDate(),
        row.linkId(),
        row.interestId(),
        row.note());
  }

  private static CustomerDetailResponse.ContractItem contractItem(
      CustomerReadRepository.ContractRow row) {
    return new CustomerDetailResponse.ContractItem(
        row.contractId(),
        row.propertyId(),
        row.propertyName(),
        row.dealType(),
        row.contractStatus(),
        row.signedDate(),
        row.leaseStartDate(),
        row.leaseEndDate());
  }
}
