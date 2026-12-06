package com.sairo.be.demo.service;

import com.sairo.be.demo.repository.DemoWorkspaceRepository;
import com.sairo.be.demo.repository.DemoWorkspaceRepository.VersionedRow;
import com.sairo.be.demo.service.DemoCatalog.CustomerSpec;
import com.sairo.be.demo.service.DemoCatalog.DemandSpec;
import com.sairo.be.demo.service.DemoCatalog.InterestSpec;
import com.sairo.be.demo.service.DemoCatalog.PropertySpec;
import com.sairo.be.demo.service.DemoCatalog.Side;
import com.sairo.be.demo.service.DemoCatalog.TaskSpec;
import com.sairo.be.demo.storage.DemoMultipartFile;
import com.sairo.be.demo.storage.DemoPhotoFactory;
import com.sairo.be.domain.contract.dto.response.ContractCreateResponse;
import com.sairo.be.domain.contract.dto.response.ContractFeeResponse;
import com.sairo.be.domain.contract.dto.response.PartyResponse;
import com.sairo.be.domain.contract.service.ContractCommandService;
import com.sairo.be.domain.contract.service.ContractCorrectionService;
import com.sairo.be.domain.contract.service.ContractFeeService;
import com.sairo.be.domain.customer.service.CustomerCommandService;
import com.sairo.be.domain.customer.service.CustomerConsultationService;
import com.sairo.be.domain.customer.service.CustomerLinkService;
import com.sairo.be.domain.customer.service.DemandConditionService;
import com.sairo.be.domain.home.dto.response.TaskResponse;
import com.sairo.be.domain.home.service.TaskService;
import com.sairo.be.domain.property.dto.response.PropertyCreateResponse;
import com.sairo.be.domain.property.service.PropertyCommandService;
import com.sairo.be.domain.property.service.PropertyOfferService;
import com.sairo.be.domain.property.service.PropertyPhotoService;
import com.sairo.be.global.security.StaffPrincipal;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Profile("demo")
@Component
public class DemoWorkspaceSeeder {

  private static final String PHOTO_TYPE = "image/png";

  private record FeePlan(boolean seller, long agreed, LocalDate billed, LocalDate received) {}

  private record ContractPlan(
      String key,
      String propertyKey,
      String dealType,
      DemoPersona manager,
      LocalDate signed,
      Long sale,
      Long deposit,
      Long rent,
      LocalDate balance,
      LocalDate leaseStart,
      LocalDate leaseEnd,
      String sellerKey,
      String buyerKey,
      List<FeePlan> fees) {}

  private final CustomerCommandService customers;
  private final DemandConditionService demands;
  private final CustomerLinkService links;
  private final CustomerConsultationService consultations;
  private final PropertyCommandService properties;
  private final PropertyOfferService offers;
  private final PropertyPhotoService photos;
  private final ContractCommandService contracts;
  private final ContractCorrectionService corrections;
  private final ContractFeeService fees;
  private final TaskService tasks;
  private final DemoWorkspaceRepository repository;

  public DemoWorkspaceSeeder(
      CustomerCommandService customers,
      DemandConditionService demands,
      CustomerLinkService links,
      CustomerConsultationService consultations,
      PropertyCommandService properties,
      PropertyOfferService offers,
      PropertyPhotoService photos,
      ContractCommandService contracts,
      ContractCorrectionService corrections,
      ContractFeeService fees,
      TaskService tasks,
      DemoWorkspaceRepository repository) {
    this.customers = customers;
    this.demands = demands;
    this.links = links;
    this.consultations = consultations;
    this.properties = properties;
    this.offers = offers;
    this.photos = photos;
    this.contracts = contracts;
    this.corrections = corrections;
    this.fees = fees;
    this.tasks = tasks;
    this.repository = repository;
  }

  DemoWorkspace seedGaon(DemoIdentity.Office office, DemoTimeline time, List<Long> taskIds) {
    DemoWorkspace workspace = new DemoWorkspace(office);
    seedCustomers(workspace, DemoCatalog.gaonCustomers(), time);
    seedDemands(workspace, DemoCatalog.gaonDemands());
    seedProperties(workspace, DemoCatalog.gaonProperties(), time);
    seedInterests(workspace, DemoCatalog.gaonInterests(), time);
    for (ContractPlan plan : gaonContracts(time)) {
      seedContract(workspace, plan, time);
    }
    correctGaonContracts(workspace, time);
    closeOverdueAutoTasks(workspace, time);
    taskIds.addAll(seedTasks(workspace, DemoCatalog.gaonTasks(), time));
    return workspace;
  }

  DemoWorkspace seedNarae(DemoIdentity.Office office, DemoTimeline time, List<Long> taskIds) {
    DemoWorkspace workspace = new DemoWorkspace(office);
    seedCustomers(workspace, DemoCatalog.naraeCustomers(), time);
    seedDemands(workspace, DemoCatalog.naraeDemands());
    seedProperties(workspace, DemoCatalog.naraeProperties(), time);
    seedInterests(workspace, DemoCatalog.naraeInterests(), time);
    for (ContractPlan plan : naraeContracts(time)) {
      seedContract(workspace, plan, time);
    }
    closeOverdueAutoTasks(workspace, time);
    taskIds.addAll(seedTasks(workspace, DemoCatalog.naraeTasks(), time));
    return workspace;
  }

  void backdate(
      DemoWorkspace workspace, List<CustomerSpec> customerSpecs, List<PropertySpec> propertySpecs) {
    for (CustomerSpec spec : customerSpecs) {
      repository.backdateCustomer(
          workspace.customer(spec.key()), workspace.customerCreatedAt(spec.key()));
    }
    for (PropertySpec spec : propertySpecs) {
      repository.backdateProperty(
          workspace.property(spec.key()), workspace.propertyCreatedAt(spec.key()));
    }
  }

  private void seedCustomers(DemoWorkspace workspace, List<CustomerSpec> specs, DemoTimeline time) {
    int index = 0;
    for (CustomerSpec spec : specs) {
      StaffPrincipal principal = workspace.office().principal(spec.manager());
      Instant createdAt =
          time.earlierOf(time.daysAgo(spec.ageDays(), 10 + index % 7, index % 4 * 15));
      ObjectNode body = DemoJson.object();
      body.put("isCorporation", spec.corporation());
      body.put("name", spec.name());
      body.put("managingMembershipId", principal.membershipId());
      body.put("dataSource", spec.side() == Side.OWNER ? "매물 의뢰 방문 상담" : "전화 문의");
      body.put("processingBasis", spec.side() == Side.OWNER ? "CONTRACT_PERFORMANCE" : "CONSENT");
      body.put("dataPurpose", "부동산 중개 상담과 매물 안내");
      body.put("retentionUntil", DemoJson.date(time.today().plusYears(3)));
      body.put("phone", spec.phone());
      if (spec.memo() != null) {
        body.put("memo", spec.memo());
      }
      long customerId = customers.create(principal, body, null).customerId();
      workspace.putCustomer(spec.key(), customerId, createdAt);

      ObjectNode inquiry = DemoJson.object();
      inquiry.put("occurredAt", DemoJson.dateTime(createdAt.plusSeconds(1800)));
      inquiry.put("content", firstInquiry(spec.side()));
      inquiry.put("consultationType", "FIRST_INQUIRY");
      long first = consultations.create(principal, customerId, inquiry).consultationId();
      repository.backdateConsultation(first);
      if (spec.ageDays() >= 4 && index % 3 == 0) {
        ObjectNode followup = DemoJson.object();
        Instant at = time.earlierOf(time.daysAgo(Math.max(1, spec.ageDays() / 3), 16, 30));
        followup.put("occurredAt", DemoJson.dateTime(at));
        followup.put("content", followupContent(spec.side()));
        followup.put("consultationType", "FOLLOWUP");
        repository.backdateConsultation(
            consultations.create(principal, customerId, followup).consultationId());
      }
      index++;
    }
  }

  private void seedDemands(DemoWorkspace workspace, List<DemandSpec> specs) {
    for (DemandSpec spec : specs) {
      ObjectNode body = DemoJson.object();
      body.put("dealType", spec.dealType());
      body.put("categoryId", repository.systemCategoryId(spec.category()));
      putAmount(body, "priceMin", spec.priceMin());
      putAmount(body, "priceMax", spec.priceMax());
      putAmount(body, "depositMin", spec.depositMin());
      putAmount(body, "depositMax", spec.depositMax());
      putAmount(body, "rentMin", spec.rentMin());
      putAmount(body, "rentMax", spec.rentMax());
      ArrayNode regions = DemoJson.array();
      regions.add(spec.region());
      body.set("regions", regions);
      demands.create(
          workspace.office().principal(managerOf(workspace, spec.customerKey())),
          workspace.customer(spec.customerKey()),
          body);
    }
  }

  private DemoPersona managerOf(DemoWorkspace workspace, String customerKey) {
    List<CustomerSpec> specs =
        workspace.office().staff().containsKey(DemoPersona.OWNER)
            ? DemoCatalog.gaonCustomers()
            : DemoCatalog.naraeCustomers();
    return specs.stream()
        .filter(spec -> spec.key().equals(customerKey))
        .findFirst()
        .map(CustomerSpec::manager)
        .orElseThrow();
  }

  private void seedProperties(
      DemoWorkspace workspace, List<PropertySpec> specs, DemoTimeline time) {
    int index = 0;
    for (PropertySpec spec : specs) {
      StaffPrincipal principal = workspace.office().principal(spec.manager());
      Instant createdAt =
          time.earlierOf(time.daysAgo(spec.ageDays(), 11 + index % 6, index % 4 * 10));
      ObjectNode body = DemoJson.object();
      body.put("categoryId", repository.systemCategoryId(spec.category()));
      body.put("name", spec.name());
      body.put("address", spec.address());
      body.put("addressDetail", spec.addressDetail());
      body.put("managingMembershipId", principal.membershipId());
      body.put("exclusiveAreaSqm", BigDecimal.valueOf(spec.exclusiveArea()));
      body.put("supplyAreaSqm", BigDecimal.valueOf(spec.supplyArea()));
      body.put("maintenanceFeeAmount", spec.maintenanceFee());
      body.put("maintenanceFeeItems", "공용관리비, 수도, 인터넷");
      body.put("occupancyStatus", spec.occupancy());
      body.put("moveInNegotiable", true);
      body.put("description", spec.description());
      PropertyCreateResponse created = properties.create(principal, body, null);
      long propertyId = created.propertyId();
      ObjectNode activate = DemoJson.object();
      activate.put("registrationStage", "ACTIVE");
      properties.update(principal, propertyId, created.version(), activate);

      ObjectNode offer = DemoJson.object();
      offer.put("dealType", spec.dealType());
      putAmount(offer, "salePrice", spec.salePrice());
      putAmount(offer, "depositAmount", spec.deposit());
      putAmount(offer, "monthlyRentAmount", spec.rent());
      offers.create(principal, propertyId, offer);

      for (int order = 1; order <= spec.photos(); order++) {
        String description = order == 1 ? "외관" : "거실";
        byte[] image = DemoPhotoFactory.png(spec.key() + ":" + order);
        photos.upload(
            principal,
            propertyId,
            new DemoMultipartFile(spec.key() + "-" + order + ".png", PHOTO_TYPE, image),
            description,
            order);
      }

      ObjectNode owner = DemoJson.object();
      owner.put("customerId", workspace.customer(spec.ownerKey()));
      owner.put("role", "OWNER");
      owner.put("startDate", DemoJson.date(time.today().minusYears(3).minusDays(index * 11L)));
      links.createOwnerOccupant(principal, propertyId, owner);
      workspace.putProperty(spec.key(), propertyId, createdAt);
      index++;
    }
  }

  private void seedInterests(DemoWorkspace workspace, List<InterestSpec> specs, DemoTimeline time) {
    for (InterestSpec spec : specs) {
      long customerId = workspace.customer(spec.customerKey());
      long propertyId = workspace.property(spec.propertyKey());
      ObjectNode body = DemoJson.object();
      body.put("propertyId", propertyId);
      body.put("startDate", DemoJson.date(time.day(-spec.ageDays())));
      if (spec.note() != null) {
        body.put("note", spec.note());
      }
      links.createInterest(
          workspace.office().principal(managerOf(workspace, spec.customerKey())), customerId, body);
      repository.backdateInterest(customerId, propertyId, time.daysAgo(spec.ageDays(), 15, 0));
    }
  }

  private List<ContractPlan> gaonContracts(DemoTimeline time) {
    LocalDate today = time.today();
    LocalDate thisMonth = today.minusDays(Math.min(3, today.getDayOfMonth() - 1));
    LocalDate thisMonthLater = today.minusDays(Math.min(1, today.getDayOfMonth() - 1));
    List<ContractPlan> plans = new ArrayList<>();
    plans.add(
        lease(
            "K1",
            "P01",
            "JEONSE",
            DemoPersona.OWNER,
            today.plusDays(30),
            450_000_000L,
            null,
            "C01",
            "C15",
            2));
    plans.add(
        lease(
            "K2",
            "P02",
            "MONTHLY",
            DemoPersona.AGENT,
            today.plusDays(7),
            50_000_000L,
            1_200_000L,
            "C02",
            "C16",
            2));
    plans.add(
        lease(
            "K3",
            "P03",
            "JEONSE",
            DemoPersona.AGENT2,
            today.plusDays(1),
            480_000_000L,
            null,
            "C03",
            "C17",
            2));
    plans.add(
        lease(
            "K4",
            "P04",
            "JEONSE",
            DemoPersona.OWNER,
            today.minusDays(10),
            420_000_000L,
            null,
            "C04",
            "C18",
            2));
    plans.add(
        lease(
            "K5",
            "P05",
            "MONTHLY",
            DemoPersona.AGENT,
            today.plusDays(75),
            80_000_000L,
            1_150_000L,
            "C05",
            "C19",
            2));
    plans.add(
        lease(
            "K6",
            "P06",
            "JEONSE",
            DemoPersona.AGENT2,
            today.plusDays(200),
            440_000_000L,
            null,
            "C06",
            "C20",
            2));
    plans.add(
        new ContractPlan(
            "K7",
            "P07",
            "SALE",
            DemoPersona.OWNER,
            thisMonth,
            820_000_000L,
            null,
            null,
            thisMonth.plusDays(45),
            null,
            null,
            "C07",
            "C21",
            List.of(
                new FeePlan(true, 3_600_000L, thisMonth, null),
                new FeePlan(false, 3_600_000L, thisMonth, thisMonth))));
    LocalDate lastMonth = time.lastMonth(18);
    plans.add(
        new ContractPlan(
            "K8",
            "P08",
            "SALE",
            DemoPersona.AGENT,
            lastMonth,
            760_000_000L,
            null,
            null,
            lastMonth.plusDays(40),
            null,
            null,
            "C08",
            "C22",
            List.of(
                new FeePlan(true, 3_400_000L, lastMonth, lastMonth.plusDays(2)),
                new FeePlan(false, 3_400_000L, lastMonth, lastMonth.plusDays(1)))));
    LocalDate monthlySigned = time.lastMonth(25);
    LocalDate monthlyStart = today.plusDays(10);
    plans.add(
        new ContractPlan(
            "K9",
            "P09",
            "MONTHLY",
            DemoPersona.AGENT2,
            monthlySigned,
            null,
            10_000_000L,
            750_000L,
            monthlyStart,
            monthlyStart,
            monthlyStart.plusYears(1).minusDays(1),
            "C09",
            "C23",
            List.of(
                new FeePlan(true, 300_000L, monthlySigned, null),
                new FeePlan(false, 300_000L, monthlySigned, null))));
    LocalDate jeonseStart = today.plusDays(20);
    plans.add(
        new ContractPlan(
            "K10",
            "P10",
            "JEONSE",
            DemoPersona.OWNER,
            thisMonthLater,
            null,
            210_000_000L,
            null,
            jeonseStart,
            jeonseStart,
            jeonseStart.plusYears(2).minusDays(1),
            "C10",
            "C24",
            List.of(
                new FeePlan(true, 630_000L, thisMonthLater, thisMonthLater),
                new FeePlan(false, 630_000L, thisMonthLater, null))));
    LocalDate older = time.monthsAgo(2, 10);
    plans.add(
        new ContractPlan(
            "K11",
            "P11",
            "SALE",
            DemoPersona.AGENT,
            older,
            310_000_000L,
            null,
            null,
            older.plusDays(30),
            null,
            null,
            "C11",
            "C25",
            List.of(
                new FeePlan(true, 1_240_000L, older, older.plusDays(10)),
                new FeePlan(false, 1_240_000L, older, older.plusDays(10)))));
    LocalDate recent = today.minusDays(25);
    LocalDate recentStart = today.minusDays(20);
    plans.add(
        new ContractPlan(
            "K12",
            "P12",
            "MONTHLY",
            DemoPersona.AGENT2,
            recent,
            null,
            20_000_000L,
            850_000L,
            recentStart,
            recentStart,
            recentStart.plusYears(1).minusDays(1),
            "C12",
            "C26",
            List.of(
                new FeePlan(true, 400_000L, recent, recent.plusDays(5)),
                new FeePlan(false, 400_000L, recent, recent.plusDays(5)))));
    return plans;
  }

  private List<ContractPlan> naraeContracts(DemoTimeline time) {
    LocalDate today = time.today();
    LocalDate saleSigned = today.minusDays(12);
    return List.of(
        lease(
            "NK1",
            "NP1",
            "JEONSE",
            DemoPersona.PAID_OWNER,
            today.plusDays(45),
            390_000_000L,
            null,
            "N1",
            "N3",
            2),
        new ContractPlan(
            "NK2",
            "NP3",
            "SALE",
            DemoPersona.PAID_AGENT,
            saleSigned,
            280_000_000L,
            null,
            null,
            saleSigned.plusDays(30),
            null,
            null,
            "N2",
            "N6",
            List.of(
                new FeePlan(true, 1_120_000L, saleSigned, saleSigned.plusDays(3)),
                new FeePlan(false, 1_120_000L, saleSigned, saleSigned))));
  }

  private static ContractPlan lease(
      String key,
      String propertyKey,
      String dealType,
      DemoPersona manager,
      LocalDate leaseEnd,
      long deposit,
      Long rent,
      String sellerKey,
      String buyerKey,
      int years) {
    LocalDate leaseStart = leaseEnd.minusYears(years).plusDays(1);
    LocalDate signed = leaseStart.minusDays(35);
    return new ContractPlan(
        key,
        propertyKey,
        dealType,
        manager,
        signed,
        null,
        deposit,
        rent,
        leaseStart,
        leaseStart,
        leaseEnd,
        sellerKey,
        buyerKey,
        List.of());
  }

  private void seedContract(DemoWorkspace workspace, ContractPlan plan, DemoTimeline time) {
    StaffPrincipal principal = workspace.office().principal(plan.manager());
    ObjectNode body = DemoJson.object();
    body.put("dealType", plan.dealType());
    body.put("managingMembershipId", principal.membershipId());
    body.put("signedDate", DemoJson.date(plan.signed()));
    putAmount(body, "salePrice", plan.sale());
    putAmount(body, "depositAmount", plan.deposit());
    putAmount(body, "monthlyRentAmount", plan.rent());
    body.put("balanceDueDate", DemoJson.date(plan.balance()));
    if (plan.leaseStart() != null) {
      body.put("leaseStartDate", DemoJson.date(plan.leaseStart()));
      body.put("leaseEndDate", DemoJson.date(plan.leaseEnd()));
    }
    body.set("sellerLandlordParties", parties(workspace, plan.sellerKey()));
    body.set("buyerTenantParties", parties(workspace, plan.buyerKey()));
    ContractCreateResponse created =
        contracts.create(principal, workspace.property(plan.propertyKey()), body);
    workspace.putContract(plan.key(), created.contractId());

    for (FeePlan fee : plan.fees()) {
      PartyResponse payer =
          fee.seller()
              ? created.sellerLandlordParties().get(0)
              : created.buyerTenantParties().get(0);
      long tax = fee.agreed() / 10;
      ObjectNode feeBody = DemoJson.object();
      feeBody.put("payerType", fee.seller() ? "SELLER_LANDLORD" : "BUYER_TENANT");
      feeBody.put("payerPartyId", payer.partyId());
      feeBody.put("agreedFeeAmount", fee.agreed());
      feeBody.put("vatIncluded", false);
      feeBody.put("supplyAmount", fee.agreed());
      feeBody.put("taxAmount", tax);
      feeBody.put("totalAmount", fee.agreed() + tax);
      feeBody.put("billedAt", DemoJson.dateTime(time.at(fee.billed(), 17, 0)));
      feeBody.put("dueAt", DemoJson.dateTime(time.at(fee.billed().plusDays(14), 18, 0)));
      ContractFeeResponse feeResponse = fees.create(principal, created.contractId(), feeBody);
      if (fee.received() != null) {
        ObjectNode receipt = DemoJson.object();
        receipt.put("transactionType", "RECEIPT");
        receipt.put("amount", fee.agreed() + tax);
        receipt.put("actualDate", DemoJson.date(fee.received()));
        receipt.put("memo", "계좌이체 입금 확인");
        fees.transact(principal, feeResponse.feeId(), receipt);
      }
    }

    if (plan.leaseStart() != null && !plan.leaseStart().isAfter(time.today())) {
      ObjectNode occupant = DemoJson.object();
      occupant.put("customerId", workspace.customer(plan.buyerKey()));
      occupant.put("role", "OCCUPANT");
      occupant.put("startDate", DemoJson.date(plan.leaseStart()));
      links.createOwnerOccupant(principal, workspace.property(plan.propertyKey()), occupant);
    }
  }

  private ArrayNode parties(DemoWorkspace workspace, String customerKey) {
    CustomerSpec spec =
        java.util.stream.Stream.concat(
                DemoCatalog.gaonCustomers().stream(), DemoCatalog.naraeCustomers().stream())
            .filter(candidate -> candidate.key().equals(customerKey))
            .findFirst()
            .orElseThrow();
    ArrayNode parties = DemoJson.array();
    ObjectNode party = parties.addObject();
    party.put("name", spec.name());
    party.put("phone", spec.phone());
    party.put("customerId", workspace.customer(customerKey));
    return parties;
  }

  private void correctGaonContracts(DemoWorkspace workspace, DemoTimeline time) {
    correct(workspace, "K7", DemoPersona.OWNER, "매매대금 조정 합의 반영", time, 815_000_000L, null, null);
    correct(workspace, "K5", DemoPersona.AGENT, "월세 조정 합의 반영", time, null, 80_000_000L, 1_100_000L);
  }

  private void correct(
      DemoWorkspace workspace,
      String key,
      DemoPersona manager,
      String reason,
      DemoTimeline time,
      Long sale,
      Long deposit,
      Long rent) {
    StaffPrincipal principal = workspace.office().principal(manager);
    long contractId = workspace.contract(key);
    ContractPlan plan =
        java.util.stream.Stream.concat(gaonContracts(time).stream(), naraeContracts(time).stream())
            .filter(candidate -> candidate.key().equals(key))
            .findFirst()
            .orElseThrow();
    ObjectNode body = DemoJson.object();
    body.put("baseRevisionId", repository.latestRevisionId(contractId));
    body.put("reason", reason);
    body.put("effectiveAt", DemoJson.dateTime(time.hoursAgo(20)));
    body.put("signedDate", DemoJson.date(plan.signed()));
    body.put("dealType", plan.dealType());
    putNullable(body, "salePrice", sale != null ? sale : plan.sale());
    putNullable(body, "depositAmount", deposit != null ? deposit : plan.deposit());
    putNullable(body, "monthlyRentAmount", rent != null ? rent : plan.rent());
    body.put("balanceDueDate", DemoJson.date(plan.balance()));
    body.putNull("balanceDueDatePendingReason");
    if (plan.leaseStart() != null) {
      body.put("leaseStartDate", DemoJson.date(plan.leaseStart()));
      body.put("leaseEndDate", DemoJson.date(plan.leaseEnd()));
    } else {
      body.putNull("leaseStartDate");
      body.putNull("leaseEndDate");
    }
    body.set(
        "sellerLandlordParties", correctionParties(workspace, contractId, plan.sellerKey(), true));
    body.set(
        "buyerTenantParties", correctionParties(workspace, contractId, plan.buyerKey(), false));
    corrections.correct(principal, contractId, repository.contractVersion(contractId), body);
  }

  private ArrayNode correctionParties(
      DemoWorkspace workspace, long contractId, String customerKey, boolean seller) {
    ArrayNode parties = parties(workspace, customerKey);
    ObjectNode party = (ObjectNode) parties.get(0);
    DemoWorkspaceRepository.PartyRow row = repository.party(contractId, seller);
    party.put("partyId", row.id());
    party.put("sequenceNo", row.sequenceNo());
    return parties;
  }

  private void closeOverdueAutoTasks(DemoWorkspace workspace, DemoTimeline time) {
    StaffPrincipal owner = ownerPrincipal(workspace);
    for (VersionedRow task :
        repository.overdueAutoTasks(workspace.officeId(), "CONTRACT_BALANCE", time.today())) {
      ObjectNode body = DemoJson.object();
      body.put("status", "DONE");
      tasks.update(owner, task.id(), task.version(), body);
    }
  }

  private List<Long> seedTasks(DemoWorkspace workspace, List<TaskSpec> specs, DemoTimeline time) {
    List<Long> ids = new ArrayList<>();
    for (TaskSpec spec : specs) {
      StaffPrincipal assignee = workspace.office().principal(spec.assignee());
      StaffPrincipal author =
          spec.assignee() == DemoPersona.ASSISTANT ? assignee : ownerPrincipal(workspace);
      ObjectNode body = DemoJson.object();
      body.put("title", spec.title());
      body.put("assigneeMembershipId", assignee.membershipId());
      body.put("dueDate", DemoJson.date(time.day(spec.dueOffset())));
      if (spec.dueTime() != null) {
        body.put("dueTime", spec.dueTime());
      }
      if (spec.customerKey() != null) {
        body.put("relatedCustomerId", workspace.customer(spec.customerKey()));
      }
      if (spec.propertyKey() != null) {
        body.put("relatedPropertyId", workspace.property(spec.propertyKey()));
      }
      if (spec.memo() != null) {
        body.put("memo", spec.memo());
      }
      TaskResponse created = tasks.create(author, body);
      if (spec.done()) {
        ObjectNode done = DemoJson.object();
        done.put("status", "DONE");
        tasks.update(author, created.taskId(), created.version(), done);
      }
      ids.add(created.taskId());
    }
    return ids;
  }

  private static StaffPrincipal ownerPrincipal(DemoWorkspace workspace) {
    DemoPersona owner =
        workspace.office().staff().containsKey(DemoPersona.OWNER)
            ? DemoPersona.OWNER
            : DemoPersona.PAID_OWNER;
    return workspace.office().principal(owner);
  }

  private static void putAmount(ObjectNode body, String key, Long value) {
    if (value != null) {
      body.put(key, value);
    }
  }

  private static void putNullable(ObjectNode body, String key, Long value) {
    if (value == null) {
      body.putNull(key);
    } else {
      body.put(key, value);
    }
  }

  private static String firstInquiry(Side side) {
    return switch (side) {
      case OWNER -> "보유 매물 중개 의뢰 상담. 희망 조건과 입주 가능 시기를 확인함.";
      case BUYER -> "매수 문의. 희망 단지와 예산, 대출 계획을 확인함.";
      case TENANT -> "임차 문의. 희망 보증금과 입주 시기, 반려동물 여부를 확인함.";
    };
  }

  private static String followupContent(Side side) {
    return switch (side) {
      case OWNER -> "시세 변동 안내 후 호가 조정 여부를 다시 상의함.";
      case BUYER -> "추천 매물 2건 안내, 주말 방문 가능 시간 확인 요청.";
      case TENANT -> "조건에 맞는 매물 안내, 방문 일정 조율 예정.";
    };
  }
}
