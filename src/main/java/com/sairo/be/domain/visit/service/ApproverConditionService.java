package com.sairo.be.domain.visit.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.legal.service.GuestLinkConsentCatalog.Purpose;
import com.sairo.be.domain.property.service.PropertyReferenceService;
import com.sairo.be.domain.visit.dto.response.ApproverConditionHistoryResponse;
import com.sairo.be.domain.visit.dto.response.ApproverConditionImpactPreviewResponse;
import com.sairo.be.domain.visit.dto.response.ApproverConditionImpactPreviewResponse.AffectedItem;
import com.sairo.be.domain.visit.dto.response.ApproverConditionResponse;
import com.sairo.be.domain.visit.dto.response.ApproverConditionResponse.DateRuleView;
import com.sairo.be.domain.visit.dto.response.ApproverConditionResponse.LimitView;
import com.sairo.be.domain.visit.dto.response.ApproverConditionResponse.PrivacyNotice;
import com.sairo.be.domain.visit.dto.response.ApproverConditionResponse.WindowView;
import com.sairo.be.domain.visit.entity.ConditionStatus;
import com.sairo.be.domain.visit.entity.ConsentGuestNoticeAck;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.InputSource;
import com.sairo.be.domain.visit.entity.PropertyAccessApproval;
import com.sairo.be.domain.visit.entity.RescheduleTriggerType;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitApproverCondition;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.ApproverConditionRowRepository;
import com.sairo.be.domain.visit.repository.ApproverProfileRepository;
import com.sairo.be.domain.visit.repository.ApproverProfileRepository.AppliedItem;
import com.sairo.be.domain.visit.repository.ConfirmedVisitRepository;
import com.sairo.be.domain.visit.repository.ConsentGuestNoticeAckRepository;
import com.sairo.be.domain.visit.repository.PropertyAccessApprovalRepository;
import com.sairo.be.domain.visit.repository.VisitApproverConditionRepository;
import com.sairo.be.domain.visit.repository.VisitApproverPropertyLinkRepository;
import com.sairo.be.domain.visit.repository.VisitApproverPropertyLinkRepository.LinkHead;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.domain.visit.repository.VisitLockRepository;
import com.sairo.be.domain.visit.service.ApproverConditionEvaluator.Violation;
import com.sairo.be.domain.visit.service.ApproverConditionParser.Mode;
import com.sairo.be.domain.visit.service.ApproverConditionParser.Parsed;
import com.sairo.be.domain.visit.service.ConditionSpec.DateRule;
import com.sairo.be.domain.visit.service.ConditionSpec.Limit;
import com.sairo.be.domain.visit.service.ConditionSpec.Window;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ApproverConditionService {

  static final String IMPACT_REASON = "승인자 조건 변경으로 확정 방문이 새 조건과 맞지 않음";

  private final ApprovalAccess access;
  private final PropertyAccessApprovalRepository approvalRepository;
  private final VisitApproverConditionRepository conditionRepository;
  private final ApproverConditionRowRepository rowRepository;
  private final VisitApproverPropertyLinkRepository linkRepository;
  private final ConfirmedVisitRepository confirmedVisits;
  private final VisitCoordinationRepository coordinationRepository;
  private final CoordinationStatusService statusService;
  private final VisitRescheduleRecovery rescheduleRecovery;
  private final VisitScheduleLocks locks;
  private final VisitLockRepository lockRepository;
  private final ConsentGuestNoticeAckRepository ackRepository;
  private final PropertyReferenceService propertyReferences;
  private final ApproverLinkNoticeProvider noticeProvider;
  private final PublicApproverLinkResolver linkResolver;
  private final ApproverLinkAccessRecorder accessRecorder;
  private final ApproverPortalAccess portalAccess;
  private final ApproverProfileRepository profileRepository;
  private final OfficeWriteRestriction writeRestriction;
  private final Clock clock;

  private final OfficeConsentRestriction consentRestriction;
  private final GuestLinkConsentService guestConsent;

  public ApproverConditionService(
      ApprovalAccess access,
      PropertyAccessApprovalRepository approvalRepository,
      VisitApproverConditionRepository conditionRepository,
      ApproverConditionRowRepository rowRepository,
      VisitApproverPropertyLinkRepository linkRepository,
      ConfirmedVisitRepository confirmedVisits,
      VisitCoordinationRepository coordinationRepository,
      CoordinationStatusService statusService,
      VisitRescheduleRecovery rescheduleRecovery,
      VisitScheduleLocks locks,
      VisitLockRepository lockRepository,
      ConsentGuestNoticeAckRepository ackRepository,
      PropertyReferenceService propertyReferences,
      ApproverLinkNoticeProvider noticeProvider,
      PublicApproverLinkResolver linkResolver,
      ApproverLinkAccessRecorder accessRecorder,
      ApproverPortalAccess portalAccess,
      ApproverProfileRepository profileRepository,
      OfficeWriteRestriction writeRestriction,
      Clock clock,
      OfficeConsentRestriction consentRestriction,
      GuestLinkConsentService guestConsent) {
    this.consentRestriction = consentRestriction;
    this.guestConsent = guestConsent;
    this.access = access;
    this.approvalRepository = approvalRepository;
    this.conditionRepository = conditionRepository;
    this.rowRepository = rowRepository;
    this.linkRepository = linkRepository;
    this.confirmedVisits = confirmedVisits;
    this.coordinationRepository = coordinationRepository;
    this.statusService = statusService;
    this.rescheduleRecovery = rescheduleRecovery;
    this.locks = locks;
    this.lockRepository = lockRepository;
    this.ackRepository = ackRepository;
    this.propertyReferences = propertyReferences;
    this.noticeProvider = noticeProvider;
    this.linkResolver = linkResolver;
    this.accessRecorder = accessRecorder;
    this.portalAccess = portalAccess;
    this.profileRepository = profileRepository;
    this.writeRestriction = writeRestriction;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public ApproverConditionHistoryResponse history(
      StaffPrincipal principal, Long propertyId, Long approvalId) {
    access.view(principal, propertyId, approvalId);
    List<ApproverConditionHistoryResponse.Item> items = new ArrayList<>();
    for (VisitApproverCondition condition :
        conditionRepository.findByApprovalIdOrderByVersionNoDesc(approvalId)) {
      List<WindowView> windows =
          rowRepository.windowsOf(condition.getId()).stream()
              .map(ApproverConditionService::windowView)
              .toList();
      List<DateRuleView> rules =
          rowRepository.dateRulesOf(condition.getId()).stream()
              .map(ApproverConditionService::dateRuleView)
              .toList();
      items.add(
          new ApproverConditionHistoryResponse.Item(
              condition.getId(),
              condition.getApprovalId(),
              condition.getVersionNo(),
              condition.getStatus().name(),
              TimeRules.toDisplayOffset(condition.getAppliesFrom()),
              TimeRules.toDisplayOffset(condition.getAppliesUntil()),
              condition.getMaxVisitsPerDay(),
              condition.getMinGapMinutes(),
              condition.getMinLeadMinutes(),
              condition.getSingleVisitMaxMinutes(),
              name(condition.getGroupingPreference()),
              condition.getSource().name(),
              windows,
              TimeRules.toDisplayOffset(condition.getRegisteredAt()),
              condition.getSupersededAt() == null
                  ? null
                  : TimeRules.toDisplayOffset(condition.getSupersededAt()),
              rules,
              0,
              condition.getEnteredByProfileId() != null));
    }
    return new ApproverConditionHistoryResponse(items);
  }

  @Transactional
  public ApproverConditionResponse proxy(
      StaffPrincipal principal, Long propertyId, Long approvalId, JsonNode body) {
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    access.requireAgentOrOwner(principal);
    access.requireReadableProperty(principal, propertyId);
    Set<Long> offices = lockOffices(approvalId, principal.officeId());
    PropertyAccessApproval approval = access.lock(principal, propertyId, approvalId);
    Parsed parsed = ApproverConditionParser.parse(body, Mode.PROXY);
    Instant now = now();
    if (!approval.isPrimary() || !approval.isUsableAt(now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Optional<VisitApproverCondition> active =
        conditionRepository.findFirstByApprovalIdAndStatus(approvalId, ConditionStatus.ACTIVE);
    if (active.isPresent() && active.get().getSource() == InputSource.DIRECT) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return save(
        impactOf(offices, approval, parsed.spec()),
        approval,
        parsed,
        InputSource.PROXY,
        principal.membershipId(),
        null,
        null,
        noticeProvider.current(),
        null,
        principal.membershipId());
  }

  @Transactional
  public ApproverConditionResponse get(String token, String clientIp) {
    LinkHead head = linkResolver.resolve(token, clientIp);
    touch(head.getId());
    PropertyAccessApproval approval =
        approvalRepository
            .findById(head.getApprovalId())
            .orElseThrow(() -> new BusinessException(ErrorCode.PUBLIC_LINK_NOT_FOUND));
    return activeView(approval);
  }

  /** 승인자 세션으로 활성 조건을 읽는다. 공동 승인자는 대표 승인자 출입승인의 조건을 읽는다. */
  @Transactional(readOnly = true)
  public ApproverConditionResponse getForProfile(Long profileId, Long approvalId) {
    return activeView(portalAccess.linked(profileId, approvalId));
  }

  private ApproverConditionResponse activeView(PropertyAccessApproval approval) {
    Long conditionApprovalId = approval.getId();
    if (!approval.isPrimary()) {
      conditionApprovalId =
          approvalRepository.findUsablePrimaries(approval.getPropertyId(), now()).stream()
              .map(PropertyAccessApproval::getId)
              .findFirst()
              .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    }
    VisitApproverCondition condition =
        conditionRepository
            .findFirstByApprovalIdAndStatus(conditionApprovalId, ConditionStatus.ACTIVE)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return response(condition, List.of(), 0, noticeProvider.current());
  }

  @Transactional
  public ApproverConditionResponse put(
      String token, JsonNode body, String idempotencyKey, String clientIp) {
    LinkHead head = linkResolver.resolve(token, clientIp);
    Parsed parsed = ApproverConditionParser.parse(body, Mode.LINK_SAVE);
    GuestLinkConsentInput.Claim claim = GuestLinkConsentInput.parse(body);
    Set<Long> offices = lockOffices(head.getApprovalId());
    PropertyAccessApproval approval = lockForLinkWrite(head);
    ApproverLinkNoticeProvider.Notice notice = noticeProvider.current();
    if (!notice.noticeVersion().equals(parsed.acknowledgedNoticeVersion())) {
      throw new BusinessException(ErrorCode.NOTICE_VERSION_CHANGED);
    }
    GuestLinkConsentService.Verified consent = guestConsent.verify(Purpose.APPROVER, claim);
    Instant now = now();
    if (!approval.isUsableAt(now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    touch(head.getId());
    Optional<VisitApproverCondition> active =
        conditionRepository.findFirstByApprovalIdAndStatus(
            approval.getId(), ConditionStatus.ACTIVE);
    if (isRetry(idempotencyKey, active, parsed)) {
      return response(
          active.get(), parsed.normalizedRanges(), parsed.dateRuleReplacedCount(), notice);
    }
    return save(
        impactOf(offices, approval, parsed.spec()),
        approval,
        parsed,
        InputSource.DIRECT,
        null,
        head.getId(),
        null,
        notice,
        consent,
        null);
  }

  /** 승인자 세션으로 조건 새 버전을 등록한다. 입력한 프로필을 조건 버전과 안내 확인 기록에 남긴다. */
  @Transactional
  public ApproverConditionResponse putForProfile(
      Long profileId, Long approvalId, JsonNode body, String idempotencyKey) {
    Parsed parsed = ApproverConditionParser.parse(body, Mode.LINK_SAVE);
    GuestLinkConsentInput.Claim claim = GuestLinkConsentInput.parse(body);
    portalAccess.primary(profileId, approvalId);
    Set<Long> offices = lockOffices(approvalId);
    PropertyAccessApproval approval = portalAccess.lockForWrite(profileId, approvalId);
    ApproverLinkNoticeProvider.Notice notice = noticeProvider.current();
    if (!notice.noticeVersion().equals(parsed.acknowledgedNoticeVersion())) {
      throw new BusinessException(ErrorCode.NOTICE_VERSION_CHANGED);
    }
    GuestLinkConsentService.Verified consent = guestConsent.verify(Purpose.APPROVER, claim);
    Instant now = now();
    if (!approval.isUsableAt(now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Optional<VisitApproverCondition> active =
        conditionRepository.findFirstByApprovalIdAndStatus(
            approval.getId(), ConditionStatus.ACTIVE);
    if (isRetry(idempotencyKey, active, parsed)) {
      return response(
          active.get(), parsed.normalizedRanges(), parsed.dateRuleReplacedCount(), notice);
    }
    return save(
        impactOf(offices, approval, parsed.spec()),
        approval,
        parsed,
        InputSource.DIRECT,
        null,
        null,
        profileId,
        notice,
        consent,
        null);
  }

  @Transactional
  public ApproverConditionImpactPreviewResponse previewForProfile(
      Long profileId, Long approvalId, JsonNode body) {
    Parsed parsed = ApproverConditionParser.parse(body, Mode.LINK_PREVIEW);
    PropertyAccessApproval approval = portalAccess.lockForWrite(profileId, approvalId);
    List<AffectedItem> affected = affectedFor(approval.getId(), parsed.spec());
    return new ApproverConditionImpactPreviewResponse(!affected.isEmpty(), affected);
  }

  /** 출입승인 한 건에 새 조건을 적용했을 때 영향받는 확정 방문이다. 저장하지 않는다. */
  @Transactional(readOnly = true)
  public List<AffectedItem> affectedFor(Long approvalId, ConditionSpec spec) {
    return affectedItems(
        ApproverConditionEvaluator.evaluate(
            spec, confirmedVisits.findByApproval(approvalId), now()));
  }

  public record BulkItemOutcome(
      String result,
      Long conditionId,
      Integer versionNo,
      String failureCode,
      int affectedItemCount) {}

  /** 일괄 적용의 출입승인 한 건이다. 출입승인마다 독립 트랜잭션이며 다른 출입승인은 잠그지 않는다. 영향 방문이 있는데 확인 목록에 없으면 적용하지 않는다. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public BulkItemOutcome applyBulkItem(
      Long profileId,
      Long approvalId,
      Parsed parsed,
      boolean impactAcknowledged,
      boolean keepSameContent,
      ApproverLinkNoticeProvider.Notice notice,
      GuestLinkConsentService.Verified consent) {
    if (!profileRepository.isLinked(profileId, approvalId)) {
      return new BulkItemOutcome("FAILED", null, null, "NOT_LINKED", 0);
    }
    Set<Long> offices = lockOffices(approvalId);
    Optional<PropertyAccessApproval> locked = access.lockLatest(approvalId);
    if (locked.isEmpty() || !profileRepository.isLinked(profileId, approvalId)) {
      return new BulkItemOutcome("FAILED", null, null, "NOT_LINKED", 0);
    }
    PropertyAccessApproval approval = locked.get();
    if (!approval.isPrimary()) {
      return new BulkItemOutcome("FAILED", null, null, "NOT_PRIMARY", 0);
    }
    Instant now = now();
    if (!approval.isUsableAt(now)) {
      return new BulkItemOutcome("FAILED", null, null, "APPROVAL_INACTIVE", 0);
    }
    if (propertyOfficeRestricted(approval)) {
      return new BulkItemOutcome("FAILED", null, null, "OFFICE_RESTRICTED", 0);
    }
    Impact impact = impactOf(offices, approval, parsed.spec());
    if (!approval.isUsableAt(impact.now())) {
      return new BulkItemOutcome("FAILED", null, null, "APPROVAL_INACTIVE", 0);
    }
    int affected = impact.violations().size();
    if (affected > 0 && !impactAcknowledged) {
      return new BulkItemOutcome("NEEDS_IMPACT_ACK", null, null, null, affected);
    }
    Optional<VisitApproverCondition> saved =
        conditionRepository
            .findFirstByApprovalIdAndStatus(approvalId, ConditionStatus.ACTIVE)
            .filter(current -> keepSameContent)
            .filter(current -> profileId.equals(current.getEnteredByProfileId()))
            .filter(current -> sameContent(current, parsed.spec()))
            .filter(current -> acknowledged(approval, current, notice, consent));
    if (saved.isPresent()) {
      return new BulkItemOutcome(
          "APPLIED", saved.get().getId(), saved.get().getVersionNo(), null, affected);
    }
    Parsed acknowledged =
        new Parsed(
            parsed.spec(),
            parsed.normalizedRanges(),
            parsed.dateRuleReplacedCount(),
            true,
            notice.noticeVersion());
    ApproverConditionResponse registered =
        save(
            impact,
            approval,
            acknowledged,
            InputSource.DIRECT,
            null,
            null,
            profileId,
            notice,
            consent,
            null);
    return new BulkItemOutcome(
        "APPLIED", registered.conditionId(), registered.versionNo(), null, affected);
  }

  @Transactional(readOnly = true)
  public Optional<BulkItemOutcome> applied(AppliedItem item, ConditionSpec spec) {
    return conditionRepository
        .findById(item.conditionId())
        .filter(condition -> sameContent(condition, spec))
        .map(
            condition ->
                new BulkItemOutcome(
                    "APPLIED",
                    condition.getId(),
                    condition.getVersionNo(),
                    null,
                    item.affectedItemCount()));
  }

  private boolean acknowledged(
      PropertyAccessApproval approval,
      VisitApproverCondition condition,
      ApproverLinkNoticeProvider.Notice notice,
      GuestLinkConsentService.Verified consent) {
    return propertyReferences
        .find(approval.getPropertyId())
        .map(PropertyReferenceService.PropertySummary::officeId)
        .filter(
            officeId ->
                acknowledged(officeId, condition, notice.noticeCode(), notice.noticeVersion())
                    && acknowledged(
                        officeId, condition, consent.termsCode(), consent.termsVersion()))
        .isPresent();
  }

  private boolean acknowledged(
      Long officeId, VisitApproverCondition condition, String termsCode, String termsVersion) {
    return ackRepository.acknowledged(
        officeId,
        condition.getRegisteredAt(),
        condition.getEnteredByProfileId(),
        ConsentGuestNoticeAck.ACTION_CONDITION_SAVE,
        termsCode,
        termsVersion);
  }

  public boolean propertyOfficeRestricted(PropertyAccessApproval approval) {
    return propertyReferences
        .find(approval.getPropertyId())
        .map(PropertyReferenceService.PropertySummary::officeId)
        .filter(writeRestriction::restricted)
        .isPresent();
  }

  @Transactional
  public ApproverConditionImpactPreviewResponse preview(
      String token, JsonNode body, String clientIp) {
    LinkHead head = linkResolver.resolve(token, clientIp);
    Parsed parsed = ApproverConditionParser.parse(body, Mode.LINK_PREVIEW);
    PropertyAccessApproval approval = lockForLinkWrite(head);
    touch(head.getId());
    List<AffectedItem> affected =
        affectedItems(
            ApproverConditionEvaluator.evaluate(
                parsed.spec(), confirmedVisits.findByApproval(approval.getId()), now()));
    return new ApproverConditionImpactPreviewResponse(!affected.isEmpty(), affected);
  }

  private PropertyAccessApproval lockForLinkWrite(LinkHead head) {
    PropertyAccessApproval approval =
        access
            .lockLatest(head.getApprovalId())
            .orElseThrow(() -> new BusinessException(ErrorCode.PUBLIC_LINK_NOT_FOUND));
    if (linkRepository.findById(head.getId()).filter(l -> l.getRevokedAt() == null).isEmpty()) {
      throw new BusinessException(ErrorCode.PUBLIC_LINK_NOT_FOUND);
    }
    if (!approval.isPrimary()) {
      throw new BusinessException(ErrorCode.APPROVER_READ_ONLY);
    }
    return approval;
  }

  private Set<Long> lockOffices(Long approvalId, Long... officeIds) {
    return locks.offices(lockRepository.upcomingOfApproval(approvalId, now()), officeIds);
  }

  private record Impact(List<Long> coordinationIds, List<Violation> violations, Instant now) {}

  private Impact impactOf(Set<Long> offices, PropertyAccessApproval approval, ConditionSpec spec) {
    List<Long> coordinationIds = lockRepository.upcomingOfApproval(approval.getId(), now());
    if (!locks.coordinations(offices, coordinationIds, null)) {
      throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }
    Instant now = now();
    return new Impact(
        coordinationIds,
        ApproverConditionEvaluator.evaluate(
            spec, confirmedVisits.findByApproval(approval.getId()), now),
        now);
  }

  private ApproverConditionResponse save(
      Impact impact,
      PropertyAccessApproval approval,
      Parsed parsed,
      InputSource source,
      Long recordedByMembershipId,
      Long linkId,
      Long profileId,
      ApproverLinkNoticeProvider.Notice notice,
      GuestLinkConsentService.Verified consent,
      Long actorMembershipId) {
    ConditionSpec spec = parsed.spec();
    Instant now = impact.now();
    if (!approval.isUsableAt(now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    List<AffectedItem> affected = affectedItems(impact.violations());
    if (!affected.isEmpty() && !parsed.impactAcknowledged()) {
      throw BusinessException.impactNotAcknowledged(affected);
    }
    conditionRepository
        .findFirstByApprovalIdAndStatus(approval.getId(), ConditionStatus.ACTIVE)
        .ifPresent(
            previous -> {
              previous.supersede(now);
              conditionRepository.saveAndFlush(previous);
            });
    int versionNo = conditionRepository.maxVersionNo(approval.getId()) + 1;
    VisitApproverCondition registered =
        VisitApproverCondition.register(
            approval.getId(),
            versionNo,
            spec.appliesFrom().truncatedTo(ChronoUnit.MICROS),
            spec.appliesUntil().truncatedTo(ChronoUnit.MICROS),
            spec.maxVisitsPerDay(),
            spec.minGapMinutes(),
            spec.minLeadMinutes(),
            spec.singleVisitMaxMinutes(),
            spec.groupingPreference(),
            source,
            recordedByMembershipId,
            now);
    if (profileId != null) {
      registered.enteredBy(profileId);
    }
    VisitApproverCondition saved = conditionRepository.saveAndFlush(registered);
    rowRepository.saveWindows(saved.getId(), spec.windows());
    rowRepository.saveDateRules(saved.getId(), spec.dateRules());
    if (linkId != null || profileId != null) {
      Long officeId =
          propertyReferences
              .find(approval.getPropertyId())
              .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND))
              .officeId();
      ackRepository.save(
          linkId != null
              ? ConsentGuestNoticeAck.approverConditionSave(
                  officeId, linkId, notice.noticeCode(), notice.noticeVersion(), versionNo, now)
              : ConsentGuestNoticeAck.portal(
                  officeId,
                  profileId,
                  notice.noticeCode(),
                  notice.noticeVersion(),
                  ConsentGuestNoticeAck.ACTION_CONDITION_SAVE,
                  versionNo,
                  now));
      if (consent == null) {
        throw new IllegalStateException("비회원 조건 저장에는 개인정보 수집·이용 동의가 필요합니다.");
      }
      if (linkId != null) {
        guestConsent.recordApproverLink(
            consent, officeId, linkId, ConsentGuestNoticeAck.ACTION_CONDITION_SAVE, versionNo, now);
      } else {
        guestConsent.recordApproverProfile(
            consent,
            officeId,
            profileId,
            ConsentGuestNoticeAck.ACTION_CONDITION_SAVE,
            versionNo,
            now);
      }
    }
    markImpact(
        impact.coordinationIds(),
        impact.violations(),
        source == InputSource.PROXY ? StatusChangeSource.STAFF : StatusChangeSource.APPROVER,
        actorMembershipId);
    return response(saved, parsed.normalizedRanges(), parsed.dateRuleReplacedCount(), notice);
  }

  private void markImpact(
      List<Long> coordinationIds,
      List<Violation> violations,
      StatusChangeSource source,
      Long actorMembershipId) {
    Set<Long> broken = new HashSet<>();
    for (Violation violation : violations) {
      broken.add(violation.visit().coordinationId());
      confirmedVisits.recordConditionChangeNotice(
          violation.visit().requestId(), violation.visit().applicantMembershipId());
    }
    for (Long coordinationId : coordinationIds) {
      VisitCoordination coordination =
          coordinationRepository.findById(coordinationId).orElseThrow();
      if (coordination.isRescheduledByVisitCheck()) {
        rescheduleRecovery.recover(coordination, source, actorMembershipId);
      } else if (broken.contains(coordinationId)
          && coordination.getStatus() == CoordinationStatus.CONFIRMED) {
        statusService.raiseReschedule(
            coordination,
            RescheduleTriggerType.SCHEDULE_CHANGED,
            source,
            actorMembershipId,
            IMPACT_REASON);
      }
    }
  }

  private boolean isRetry(
      String idempotencyKey, Optional<VisitApproverCondition> active, Parsed parsed) {
    return idempotencyKey != null
        && !idempotencyKey.isBlank()
        && active.filter(current -> sameContent(current, parsed.spec())).isPresent();
  }

  private boolean sameContent(VisitApproverCondition current, ConditionSpec spec) {
    if (current.getSource() != InputSource.DIRECT
        || !current.getAppliesFrom().equals(spec.appliesFrom().truncatedTo(ChronoUnit.MICROS))
        || !current.getAppliesUntil().equals(spec.appliesUntil().truncatedTo(ChronoUnit.MICROS))
        || !java.util.Objects.equals(current.getMaxVisitsPerDay(), spec.maxVisitsPerDay())
        || !java.util.Objects.equals(current.getMinGapMinutes(), spec.minGapMinutes())
        || !java.util.Objects.equals(current.getMinLeadMinutes(), spec.minLeadMinutes())
        || !java.util.Objects.equals(
            current.getSingleVisitMaxMinutes(), spec.singleVisitMaxMinutes())
        || current.getGroupingPreference() != spec.groupingPreference()) {
      return false;
    }
    return new HashSet<>(rowRepository.windowsOf(current.getId()))
            .equals(new HashSet<>(spec.windows()))
        && new HashSet<>(rowRepository.dateRulesOf(current.getId()))
            .equals(new HashSet<>(spec.dateRules()));
  }

  private void touch(Long linkId) {
    accessRecorder.record(linkId);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private static List<AffectedItem> affectedItems(List<Violation> violations) {
    return violations.stream()
        .map(
            violation ->
                new AffectedItem(
                    violation.visit().scheduleItemId(),
                    TimeRules.toDisplayOffset(violation.visit().startAt()),
                    TimeRules.toDisplayOffset(violation.visit().endAt()),
                    violation.rules()))
        .toList();
  }

  private ApproverConditionResponse response(
      VisitApproverCondition condition,
      List<Window> normalizedRanges,
      int replacedCount,
      ApproverLinkNoticeProvider.Notice notice) {
    List<WindowView> windows =
        rowRepository.windowsOf(condition.getId()).stream()
            .map(ApproverConditionService::windowView)
            .toList();
    List<DateRuleView> rules =
        rowRepository.dateRulesOf(condition.getId()).stream()
            .map(ApproverConditionService::dateRuleView)
            .toList();
    List<WindowView> normalized =
        normalizedRanges.stream().map(ApproverConditionService::windowView).toList();
    return new ApproverConditionResponse(
        condition.getId(),
        condition.getApprovalId(),
        condition.getVersionNo(),
        condition.getStatus().name(),
        TimeRules.toDisplayOffset(condition.getAppliesFrom()),
        TimeRules.toDisplayOffset(condition.getAppliesUntil()),
        condition.getMaxVisitsPerDay(),
        condition.getMinGapMinutes(),
        condition.getMinLeadMinutes(),
        condition.getSingleVisitMaxMinutes(),
        name(condition.getGroupingPreference()),
        condition.getSource().name(),
        windows,
        normalized,
        !normalized.isEmpty(),
        TimeRules.toDisplayOffset(condition.getRegisteredAt()),
        condition.getSupersededAt() == null
            ? null
            : TimeRules.toDisplayOffset(condition.getSupersededAt()),
        rules,
        replacedCount,
        condition.getEnteredByProfileId() != null,
        notice == null
            ? null
            : new PrivacyNotice(
                notice.noticeCode(),
                notice.noticeVersion(),
                notice.retentionDays(),
                noticeProvider.consent(notice)));
  }

  private static String name(Enum<?> value) {
    return value == null ? null : value.name();
  }

  static WindowView windowView(Window window) {
    return new WindowView(
        window.type().name(),
        window.weekday(),
        window.date(),
        clock(window.startMinute()),
        clock(window.endMinute()),
        window.exception());
  }

  private static DateRuleView dateRuleView(DateRule rule) {
    return new DateRuleView(
        rule.ruleDate(),
        limitView(rule.maxVisitsPerDay()),
        limitView(rule.minGap()),
        limitView(rule.minLead()),
        limitView(rule.singleVisitMax()));
  }

  private static LimitView limitView(Limit limit) {
    return limit == null ? null : new LimitView(limit.kind().name(), limit.value());
  }

  private static String clock(int minutes) {
    return String.format("%02d:%02d", minutes / 60, minutes % 60);
  }
}
