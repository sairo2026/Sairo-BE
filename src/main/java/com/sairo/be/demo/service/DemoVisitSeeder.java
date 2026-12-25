package com.sairo.be.demo.service;

import com.sairo.be.demo.repository.DemoVisitRepository;
import com.sairo.be.demo.repository.DemoVisitRepository.ItemRow;
import com.sairo.be.domain.legal.service.GuestLinkConsentCatalog;
import com.sairo.be.domain.visit.dto.response.VisitCoordinationCreateResponse;
import com.sairo.be.domain.visit.dto.response.VisitScheduleUpdateResponse;
import com.sairo.be.domain.visit.service.ApproverConditionService;
import com.sairo.be.domain.visit.service.ApproverLinkNoticeProvider;
import com.sairo.be.domain.visit.service.ApproverPropertyLinkService;
import com.sairo.be.domain.visit.service.ApproverSelectionService;
import com.sairo.be.domain.visit.service.CoordinationDisruptionService;
import com.sairo.be.domain.visit.service.CustomerLinkNoticeProvider;
import com.sairo.be.domain.visit.service.PropertyAccessApprovalService;
import com.sairo.be.domain.visit.service.PublicCustomerLinkSubmitService;
import com.sairo.be.domain.visit.service.ScheduleComposeService;
import com.sairo.be.domain.visit.service.ScheduleResultService;
import com.sairo.be.domain.visit.service.VisitCoordinationCommandService;
import com.sairo.be.domain.visit.service.VisitCustomerLinkService;
import com.sairo.be.domain.visit.service.VisitRequestSubmitService;
import com.sairo.be.global.port.VisitWorkHooks;
import com.sairo.be.global.security.StaffPrincipal;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Profile("demo")
@Component
public class DemoVisitSeeder {

  private static final String CLIENT_IP = "127.0.0.1";
  private static final int STAGING_START = 8;
  private static final int VISIT_MINUTES = 30;
  private static final int TRAVEL_MINUTES = 15;

  enum Kind {
    TIME_COLLECTING,
    COORDINATABLE,
    FINAL_CONFIRMATION_REQUIRED,
    APPLYING,
    CONFIRMED,
    RESCHEDULE_REQUIRED,
    VISIT_COMPLETED,
    VISIT_INCOMPLETE,
    CANCELLED
  }

  record VisitPlan(
      String key,
      Kind kind,
      String customerKey,
      DemoPersona manager,
      DemoPersona applicant,
      List<String> propertyKeys,
      LocalDate target,
      LocalTime slotStart,
      LocalTime slotEnd) {}

  private record Approval(long approvalId, String token) {}

  private final PropertyAccessApprovalService approvals;
  private final ApproverConditionService conditions;
  private final ApproverPropertyLinkService approverLinks;
  private final VisitCoordinationCommandService coordinations;
  private final VisitCustomerLinkService customerLinks;
  private final PublicCustomerLinkSubmitService customerSubmissions;
  private final ScheduleComposeService composer;
  private final VisitRequestSubmitService requests;
  private final ApproverSelectionService selections;
  private final ScheduleResultService results;
  private final CoordinationDisruptionService disruptions;
  private final CustomerLinkNoticeProvider customerNotice;
  private final ApproverLinkNoticeProvider approverNotice;
  private final VisitWorkHooks workHooks;
  private final DemoVisitRepository repository;
  private final EntityManager entityManager;

  public DemoVisitSeeder(
      PropertyAccessApprovalService approvals,
      ApproverConditionService conditions,
      ApproverPropertyLinkService approverLinks,
      VisitCoordinationCommandService coordinations,
      VisitCustomerLinkService customerLinks,
      PublicCustomerLinkSubmitService customerSubmissions,
      ScheduleComposeService composer,
      VisitRequestSubmitService requests,
      ApproverSelectionService selections,
      ScheduleResultService results,
      CoordinationDisruptionService disruptions,
      CustomerLinkNoticeProvider customerNotice,
      ApproverLinkNoticeProvider approverNotice,
      VisitWorkHooks workHooks,
      DemoVisitRepository repository,
      EntityManager entityManager) {
    this.approvals = approvals;
    this.conditions = conditions;
    this.approverLinks = approverLinks;
    this.coordinations = coordinations;
    this.customerLinks = customerLinks;
    this.customerSubmissions = customerSubmissions;
    this.composer = composer;
    this.requests = requests;
    this.selections = selections;
    this.results = results;
    this.disruptions = disruptions;
    this.customerNotice = customerNotice;
    this.approverNotice = approverNotice;
    this.workHooks = workHooks;
    this.repository = repository;
    this.entityManager = entityManager;
  }

  Map<String, Long> seedGaon(DemoWorkspace workspace, DemoTimeline time) {
    return seed(workspace, gaonPlans(time), DemoPersona.OWNER, time);
  }

  Map<String, Long> seedNarae(DemoWorkspace workspace, DemoTimeline time) {
    return seed(workspace, naraePlans(time), DemoPersona.PAID_OWNER, time);
  }

  private Map<String, Long> seed(
      DemoWorkspace workspace, List<VisitPlan> plans, DemoPersona owner, DemoTimeline time) {
    StaffPrincipal ownerPrincipal = workspace.office().principal(owner);
    Map<String, Approval> approvalsByProperty = new HashMap<>();
    for (VisitPlan plan : plans) {
      if (needsApproval(plan.kind())) {
        for (String propertyKey : plan.propertyKeys()) {
          approvalsByProperty.computeIfAbsent(
              propertyKey, key -> registerApproval(workspace, ownerPrincipal, key, time));
        }
      }
    }
    Map<String, Long> coordinationIds = new HashMap<>();
    int staging = STAGING_START;
    for (VisitPlan plan : plans) {
      long id = seedPlan(workspace, ownerPrincipal, plan, approvalsByProperty, time, staging++);
      coordinationIds.put(plan.key(), id);
    }
    return coordinationIds;
  }

  private static void acceptConsent(ObjectNode body) {
    ObjectNode consent = body.putObject("privacyConsent");
    consent.put("copyVersion", GuestLinkConsentCatalog.VERSION);
    consent.put("accepted", true);
  }

  private static boolean needsApproval(Kind kind) {
    return kind != Kind.TIME_COLLECTING && kind != Kind.COORDINATABLE && kind != Kind.CANCELLED;
  }

  private Approval registerApproval(
      DemoWorkspace workspace, StaffPrincipal owner, String propertyKey, DemoTimeline time) {
    long propertyId = workspace.property(propertyKey);
    Instant validFrom = time.at(-70, 9, 0);
    Instant validUntil = time.at(60, 23, 0);
    ObjectNode body = DemoJson.object();
    body.put("approverType", "OWNER");
    body.put("approverName", "시연 출입승인자 " + propertyKey);
    body.put("approverPhone", "010-0000-3" + String.format("%03d", propertyId % 1000));
    body.put("validFrom", DemoJson.dateTime(validFrom));
    body.put("validUntil", DemoJson.dateTime(validUntil));
    body.put("source", "DIRECT");
    long approvalId = approvals.register(owner, propertyId, body).approvalId();

    ObjectNode condition = DemoJson.object();
    condition.put("appliesFrom", DemoJson.dateTime(validFrom));
    condition.put("appliesUntil", DemoJson.dateTime(time.at(60, 22, 0)));
    condition.put("maxVisitsPerDay", 6);
    condition.put("minGapMinutes", 0);
    ArrayNode windows = condition.putArray("windows");
    for (int weekday = 1; weekday <= 7; weekday++) {
      ObjectNode window = windows.addObject();
      window.put("windowType", "WEEKDAY");
      window.put("weekday", weekday);
      window.putNull("windowDate");
      window.put("startsTime", "09:00");
      window.put("endsTime", "21:00");
      window.put("isException", false);
    }
    condition.put("impactAcknowledged", false);
    conditions.proxy(owner, propertyId, approvalId, condition);
    String token = approverLinks.issue(owner, propertyId, approvalId).token();
    return new Approval(approvalId, token);
  }

  private long seedPlan(
      DemoWorkspace workspace,
      StaffPrincipal owner,
      VisitPlan plan,
      Map<String, Approval> approvalsByProperty,
      DemoTimeline time,
      int stagingOffset) {
    boolean staged = needsSlots(plan.kind());
    LocalDate staging = time.day(stagingOffset);
    LocalDate periodStart = staged ? staging : plan.target();
    LocalDate periodEnd = staged ? staging : plan.target().plusDays(7);
    StaffPrincipal manager = workspace.office().principal(plan.manager());
    long customerId = workspace.customer(plan.customerKey());

    ObjectNode create = DemoJson.object();
    create.put("customerId", customerId);
    ArrayNode candidates = create.putArray("candidatePropertyIds");
    for (String propertyKey : plan.propertyKeys()) {
      candidates.add(workspace.property(propertyKey));
    }
    create.put("managerMembershipId", manager.membershipId());
    create.put("periodStartDate", DemoJson.date(periodStart));
    create.put("periodEndDate", DemoJson.date(periodEnd));
    VisitCoordinationCreateResponse created = coordinations.create(owner, create);
    long coordinationId = created.coordinationId();
    long linkId = customerLinks.issue(owner, coordinationId).linkId();

    if (plan.kind() == Kind.TIME_COLLECTING) {
      repository.extendCustomerLink(coordinationId, time.now().plus(Duration.ofDays(5)));
      return coordinationId;
    }
    if (plan.kind() == Kind.CANCELLED) {
      ObjectNode cancel = DemoJson.object();
      cancel.put("reason", "고객 일정 변경으로 이번 조율은 취소");
      disruptions.cancel(
          owner, coordinationId, repository.coordinationVersion(coordinationId), cancel);
      return coordinationId;
    }

    ObjectNode slots = DemoJson.object();
    ObjectNode slot = slots.putArray("timeSlots").addObject();
    slot.put("startsAt", DemoJson.dateTime(at(time, staging, plan.slotStart())));
    slot.put("endsAt", DemoJson.dateTime(at(time, staging, plan.slotEnd())));
    slots.put("acknowledgedNoticeVersion", customerNotice.current().noticeVersion());
    acceptConsent(slots);
    customerSubmissions.submitForVerifiedCustomer(
        linkId, workspace.officeId(), customerId, slots, null);
    int shift = (int) ChronoUnit.DAYS.between(staging, plan.target());

    if (plan.kind() == Kind.COORDINATABLE) {
      shift(coordinationId, shift);
      return coordinationId;
    }

    ObjectNode compose = DemoJson.object();
    ArrayNode items = compose.putArray("items");
    int order = 1;
    for (VisitCoordinationCreateResponse.Candidate candidate : created.candidateProperties()) {
      ObjectNode item = items.addObject();
      item.put("candidatePropertyId", candidate.candidatePropertyId());
      item.put("sortOrder", order++);
      item.put("visitDurationMinutes", VISIT_MINUTES);
      item.put("travelDurationMinutes", TRAVEL_MINUTES);
    }
    VisitScheduleUpdateResponse composed =
        composer.compose(
            owner, coordinationId, repository.coordinationVersion(coordinationId), compose);

    if (plan.kind() == Kind.FINAL_CONFIRMATION_REQUIRED) {
      shift(coordinationId, shift);
      return coordinationId;
    }

    StaffPrincipal applicant = workspace.office().principal(plan.applicant());
    List<VisitScheduleUpdateResponse.Item> suggested = composed.items();
    int requestCount = plan.kind() == Kind.APPLYING ? 1 : suggested.size();
    List<long[]> submitted = new ArrayList<>();
    for (int index = 0; index < requestCount; index++) {
      VisitScheduleUpdateResponse.Item item = suggested.get(index);
      ObjectNode request = DemoJson.object();
      request.put("candidatePropertyId", item.candidatePropertyId());
      request.put("requestedStartAt", DemoJson.dateTime(item.suggestedStartAt().toInstant()));
      request.put("requestedEndAt", DemoJson.dateTime(item.suggestedEndAt().toInstant()));
      request.put("expectedDurationMinutes", VISIT_MINUTES);
      request.put("partySize", 2);
      long requestId = requests.submit(applicant, coordinationId, request).requestId();
      submitted.add(new long[] {requestId, index});
    }

    if (plan.kind() == Kind.APPLYING) {
      shift(coordinationId, shift);
      return coordinationId;
    }

    for (long[] entry : submitted) {
      long requestId = entry[0];
      String propertyKey = plan.propertyKeys().get((int) entry[1]);
      Approval approval = approvalsByProperty.get(propertyKey);
      ObjectNode select = DemoJson.object();
      select.putArray("comparedRequestIds").add(requestId);
      select.put("selectionNote", "말씀하신 시간에 방문 가능합니다");
      select.put("acknowledgedNoticeVersion", approverNotice.current().noticeVersion());
      acceptConsent(select);
      entityManager.flush();
      selections.select(
          approval.token(),
          requestId,
          String.valueOf(repository.requestVersion(requestId)),
          null,
          select,
          CLIENT_IP);
    }

    shift(coordinationId, shift);
    for (ItemRow item : repository.items(coordinationId)) {
      if ("SCHEDULED".equals(item.result())) {
        workHooks.scheduleItemConfirmed(item.id());
      }
    }

    if (plan.kind() == Kind.RESCHEDULE_REQUIRED) {
      ObjectNode reschedule = DemoJson.object();
      reschedule.put("reason", "현 임차인 이사 일정 변경으로 방문 시간 재조율 필요");
      disruptions.reschedule(
          owner, coordinationId, repository.coordinationVersion(coordinationId), reschedule);
    } else if (plan.kind() == Kind.VISIT_COMPLETED || plan.kind() == Kind.VISIT_INCOMPLETE) {
      for (ItemRow item : repository.items(coordinationId)) {
        ObjectNode result = DemoJson.object();
        if (plan.kind() == Kind.VISIT_COMPLETED) {
          result.put("result", "COMPLETED");
          result.put("actualVisitedAt", DemoJson.dateTime(item.startAt().plusSeconds(300)));
        } else {
          result.put("result", "NO_SHOW");
        }
        results.record(owner, item.id(), repository.coordinationVersion(coordinationId), result);
        clear();
      }
      int historyShift = (int) ChronoUnit.DAYS.between(time.today(), plan.target()) - 2;
      repository.shiftHistory(coordinationId, historyShift);
      repository.settleRecordedTimes(coordinationId);
    }
    clear();
    return coordinationId;
  }

  private void shift(long coordinationId, int days) {
    entityManager.flush();
    repository.shiftSchedule(coordinationId, days);
    entityManager.clear();
  }

  private void clear() {
    entityManager.flush();
    entityManager.clear();
  }

  private static boolean needsSlots(Kind kind) {
    return kind != Kind.TIME_COLLECTING && kind != Kind.CANCELLED;
  }

  private static Instant at(DemoTimeline time, LocalDate date, LocalTime clock) {
    return time.at(date, clock.getHour(), clock.getMinute());
  }

  private static List<VisitPlan> gaonPlans(DemoTimeline time) {
    return List.of(
        plan(
            "V01",
            Kind.TIME_COLLECTING,
            "C27",
            DemoPersona.AGENT,
            null,
            List.of("P13", "P23"),
            time.day(3),
            null,
            null),
        plan(
            "V02",
            Kind.TIME_COLLECTING,
            "C28",
            DemoPersona.ASSISTANT,
            null,
            List.of("P14"),
            time.day(4),
            null,
            null),
        plan(
            "V03",
            Kind.COORDINATABLE,
            "C29",
            DemoPersona.AGENT2,
            null,
            List.of("P14", "P24"),
            time.day(4),
            "10:00",
            "12:00"),
        plan(
            "V04",
            Kind.COORDINATABLE,
            "C30",
            DemoPersona.OWNER,
            null,
            List.of("P17"),
            time.day(5),
            "18:00",
            "20:00"),
        plan(
            "V05",
            Kind.FINAL_CONFIRMATION_REQUIRED,
            "C31",
            DemoPersona.AGENT,
            null,
            List.of("P15", "P22"),
            time.day(3),
            "13:00",
            "17:00"),
        plan(
            "V06",
            Kind.APPLYING,
            "C32",
            DemoPersona.OWNER,
            DemoPersona.OWNER,
            List.of("P23"),
            time.day(2),
            "11:00",
            "12:00"),
        plan(
            "V07",
            Kind.APPLYING,
            "C33",
            DemoPersona.AGENT2,
            DemoPersona.AGENT2,
            List.of("P20", "P16"),
            time.day(6),
            "15:00",
            "16:30"),
        plan(
            "V08",
            Kind.CONFIRMED,
            "C34",
            DemoPersona.AGENT,
            DemoPersona.AGENT,
            List.of("P13", "P15"),
            time.day(0),
            "14:00",
            "15:30"),
        plan(
            "V09",
            Kind.CONFIRMED,
            "C35",
            DemoPersona.OWNER,
            DemoPersona.OWNER,
            List.of("P21"),
            time.day(0),
            "16:30",
            "17:30"),
        plan(
            "V10",
            Kind.CONFIRMED,
            "C40",
            DemoPersona.ASSISTANT,
            DemoPersona.AGENT,
            List.of("P16"),
            time.day(3),
            "11:00",
            "12:00"),
        plan(
            "V11",
            Kind.RESCHEDULE_REQUIRED,
            "C37",
            DemoPersona.AGENT2,
            DemoPersona.AGENT2,
            List.of("P18"),
            time.day(2),
            "10:00",
            "11:00"),
        plan(
            "V12",
            Kind.VISIT_COMPLETED,
            "C38",
            DemoPersona.OWNER,
            DemoPersona.OWNER,
            List.of("P13", "P21"),
            time.lastMonth(12),
            "14:00",
            "16:00"),
        plan(
            "V13",
            Kind.VISIT_COMPLETED,
            "C39",
            DemoPersona.AGENT2,
            DemoPersona.AGENT2,
            List.of("P22"),
            time.day(-2),
            "11:00",
            "12:00"),
        plan(
            "V14",
            Kind.VISIT_COMPLETED,
            "C36",
            DemoPersona.ASSISTANT,
            DemoPersona.AGENT,
            List.of("P17"),
            time.day(-5),
            "15:00",
            "16:00"),
        plan(
            "V15",
            Kind.VISIT_INCOMPLETE,
            "C26",
            DemoPersona.AGENT,
            DemoPersona.AGENT,
            List.of("P20"),
            time.day(-1),
            "17:00",
            "18:00"),
        plan(
            "V16",
            Kind.CANCELLED,
            "C22",
            DemoPersona.AGENT,
            null,
            List.of("P15"),
            time.day(5),
            null,
            null));
  }

  private static List<VisitPlan> naraePlans(DemoTimeline time) {
    return List.of(
        plan(
            "NV1",
            Kind.CONFIRMED,
            "N4",
            DemoPersona.PAID_AGENT,
            DemoPersona.PAID_AGENT,
            List.of("NP5"),
            time.day(1),
            "10:30",
            "11:30"),
        plan(
            "NV2",
            Kind.VISIT_COMPLETED,
            "N5",
            DemoPersona.PAID_OWNER,
            DemoPersona.PAID_OWNER,
            List.of("NP4"),
            time.day(-3),
            "14:00",
            "15:00"),
        plan(
            "NV3",
            Kind.TIME_COLLECTING,
            "N3",
            DemoPersona.PAID_OWNER,
            null,
            List.of("NP2"),
            time.day(2),
            null,
            null));
  }

  private static VisitPlan plan(
      String key,
      Kind kind,
      String customerKey,
      DemoPersona manager,
      DemoPersona applicant,
      List<String> propertyKeys,
      LocalDate target,
      String slotStart,
      String slotEnd) {
    return new VisitPlan(
        key,
        kind,
        customerKey,
        manager,
        applicant,
        propertyKeys,
        target,
        slotStart == null ? null : LocalTime.parse(slotStart),
        slotEnd == null ? null : LocalTime.parse(slotEnd));
  }
}
