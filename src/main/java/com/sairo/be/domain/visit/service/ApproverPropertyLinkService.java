package com.sairo.be.domain.visit.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.NEW_VISIT_LINK;

import com.sairo.be.domain.legal.service.RetentionRuleLookup;
import com.sairo.be.domain.visit.dto.response.ApproverPropertyLinkIssueResponse;
import com.sairo.be.domain.visit.dto.response.ApproverPropertyLinkStatusResponse;
import com.sairo.be.domain.visit.entity.PropertyAccessApproval;
import com.sairo.be.domain.visit.entity.VisitApproverPropertyLink;
import com.sairo.be.domain.visit.repository.VisitApproverPropertyLinkRepository;
import com.sairo.be.domain.visit.repository.VisitRequestRepository;
import com.sairo.be.domain.visit.repository.VisitReviewRepository;
import com.sairo.be.global.config.VisitReviewProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.PublicLinkIssuer;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ApproverPropertyLinkService {

  private static final String RESPONSE_PAGE = "/approver";
  static final Duration MAX_LIFETIME = Duration.ofDays(7);

  private final ApprovalAccess access;
  private final VisitApproverPropertyLinkRepository linkRepository;
  private final PublicLinkIssuer linkIssuer;
  private final RetentionRuleLookup retentionRules;
  private final VisitRequestRepository requestRepository;
  private final VisitReviewRepository reviewRepository;
  private final VisitReviewProperties reviewPolicy;
  private final OfficeWriteRestriction writeRestriction;
  private final Clock clock;

  private final OfficeConsentRestriction consentRestriction;

  public ApproverPropertyLinkService(
      ApprovalAccess access,
      VisitApproverPropertyLinkRepository linkRepository,
      PublicLinkIssuer linkIssuer,
      RetentionRuleLookup retentionRules,
      VisitRequestRepository requestRepository,
      VisitReviewRepository reviewRepository,
      VisitReviewProperties reviewPolicy,
      OfficeWriteRestriction writeRestriction,
      Clock clock,
      OfficeConsentRestriction consentRestriction) {
    this.consentRestriction = consentRestriction;
    this.access = access;
    this.linkRepository = linkRepository;
    this.linkIssuer = linkIssuer;
    this.retentionRules = retentionRules;
    this.requestRepository = requestRepository;
    this.reviewRepository = reviewRepository;
    this.reviewPolicy = reviewPolicy;
    this.writeRestriction = writeRestriction;
    this.clock = clock;
  }

  @Transactional
  public ApproverPropertyLinkIssueResponse issue(
      StaffPrincipal principal, Long propertyId, Long approvalId) {
    consentRestriction.requireWriteAllowed(principal.officeId(), NEW_VISIT_LINK);
    return issue(principal, propertyId, approvalId, null);
  }

  @Transactional
  public ApproverPropertyLinkIssueResponse reissue(
      StaffPrincipal principal, Long propertyId, Long approvalId, long expectedLinkId) {
    return issue(principal, propertyId, approvalId, expectedLinkId);
  }

  private ApproverPropertyLinkIssueResponse issue(
      StaffPrincipal principal, Long propertyId, Long approvalId, Long expectedLinkId) {
    access.requireAgentOrOwner(principal);
    PropertyAccessApproval approval = access.lock(principal, propertyId, approvalId);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Optional<Instant> reviewDeadline = reviewDeadline(approval, now);
    if (!approval.isUsableAt(now) && reviewDeadline.isEmpty()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Optional<VisitApproverPropertyLink> current =
        linkRepository.findFirstByApprovalIdAndRevokedAtIsNull(approvalId);
    Instant expiresAt = expiresAt(now, approval.getValidUntil(), reviewDeadline);
    LocalDate retentionUntil = TimeRules.displayDate(expiresAt).plusDays(retentionDays());
    if (expectedLinkId != null) {
      VisitApproverPropertyLink previous =
          current.orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
      if (!previous.getId().equals(expectedLinkId)) {
        throw new BusinessException(ErrorCode.VERSION_CONFLICT);
      }
      if (!canReissue(approval, previous, principal.officeId(), now, reviewDeadline)) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      if (previous.getRetentionUntil().isBefore(retentionUntil)) {
        retentionUntil = previous.getRetentionUntil();
        Instant retentionEnd = TimeRules.endOfDisplayDayExclusive(retentionUntil);
        if (retentionEnd.isBefore(expiresAt)) {
          expiresAt = retentionEnd;
        }
      }
    }
    current.ifPresent(
        previous -> {
          previous.revoke(now);
          linkRepository.saveAndFlush(previous);
        });
    VisitApproverPropertyLink saved =
        linkRepository.saveAndFlush(
            VisitApproverPropertyLink.issue(
                approvalId,
                HmacSupport.sha256Hex("pending:" + UUID.randomUUID()),
                principal.membershipId(),
                now,
                expiresAt,
                retentionUntil));
    PublicLinkIssuer.IssuedLink issued = linkIssuer.issue(saved.getId(), now, RESPONSE_PAGE);
    saved.bindToken(issued.tokenHash());
    linkRepository.saveAndFlush(saved);
    return new ApproverPropertyLinkIssueResponse(
        saved.getId(),
        approvalId,
        approval.getApprovalRole().name(),
        issued.token(),
        issued.url(),
        TimeRules.toDisplayOffset(saved.getIssuedAt()),
        TimeRules.toDisplayOffset(saved.getExpiresAt()));
  }

  @Transactional(readOnly = true)
  public ApproverPropertyLinkStatusResponse status(
      StaffPrincipal principal, Long propertyId, Long approvalId) {
    access.requireAgentOrOwner(principal);
    PropertyAccessApproval approval = access.view(principal, propertyId, approvalId);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    return linkRepository
        .findFirstByApprovalIdAndRevokedAtIsNull(approvalId)
        .map(
            link ->
                new ApproverPropertyLinkStatusResponse(
                    true,
                    link.getId(),
                    approval.getApprovalRole().name(),
                    TimeRules.toDisplayOffset(link.getIssuedAt()),
                    TimeRules.toDisplayOffset(link.getExpiresAt()),
                    link.getLastAccessedAt() == null
                        ? null
                        : TimeRules.toDisplayOffset(link.getLastAccessedAt()),
                    !writeRestriction.businessDataWriteBlocked(principal.officeId())
                        && canReissue(
                            approval,
                            link,
                            principal.officeId(),
                            now,
                            reviewDeadline(approval, now))))
        .orElseGet(
            () ->
                new ApproverPropertyLinkStatusResponse(
                    false, null, approval.getApprovalRole().name(), null, null, null, false));
  }

  private Optional<Instant> reviewDeadline(PropertyAccessApproval approval, Instant now) {
    if (reviewPolicy.enabled()
        && approval.isPrimary()
        && approval.getRevokedAt() == null
        && approval.getAnonymizedAt() == null) {
      return reviewRepository.latestPendingDeadline(approval.getId(), now);
    }
    return Optional.empty();
  }

  private boolean canReissue(
      PropertyAccessApproval approval,
      VisitApproverPropertyLink link,
      Long officeId,
      Instant now,
      Optional<Instant> reviewDeadline) {
    LocalDate today = TimeRules.displayDate(now);
    return link.getAnonymizedAt() == null
        && !link.getRetentionUntil().isBefore(today)
        && (reviewDeadline.isPresent()
            || (approval.isUsableAt(now)
                && requestRepository.hasCurrentApproverVisit(
                    approval.getId(), approval.getPropertyId(), officeId, now, today)));
  }

  @Transactional
  public void revoke(StaffPrincipal principal, Long propertyId, Long approvalId) {
    access.requireAgentOrOwner(principal);
    access.lock(principal, propertyId, approvalId);
    VisitApproverPropertyLink link =
        linkRepository
            .findFirstByApprovalIdAndRevokedAtIsNull(approvalId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    link.revoke(clock.instant().truncatedTo(ChronoUnit.MICROS));
    linkRepository.saveAndFlush(link);
  }

  static Instant expiresAt(Instant now, Instant validUntil, Optional<Instant> reviewDeadline) {
    Instant responseLimit = validUntil;
    if (reviewDeadline.isPresent() && reviewDeadline.get().isAfter(responseLimit)) {
      responseLimit = reviewDeadline.get();
    }
    Instant maxExpiry = now.plus(MAX_LIFETIME);
    return responseLimit.isBefore(maxExpiry) ? responseLimit : maxExpiry;
  }

  private int retentionDays() {
    return retentionRules
        .retentionDays(PropertyAccessApprovalService.RETENTION_RULE)
        .orElseThrow(() -> new IllegalStateException("승인자 개인정보 보관 규칙이 없습니다."));
  }
}
