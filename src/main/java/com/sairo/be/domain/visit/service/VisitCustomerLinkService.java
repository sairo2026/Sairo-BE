package com.sairo.be.domain.visit.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.NEW_VISIT_LINK;

import com.sairo.be.domain.legal.service.RetentionRuleLookup;
import com.sairo.be.domain.visit.dto.response.CustomerLinkIssueResponse;
import com.sairo.be.domain.visit.dto.response.CustomerLinkReissueResponse;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitCustomerLink;
import com.sairo.be.domain.visit.entity.VisitCustomerTimeSlot;
import com.sairo.be.domain.visit.repository.VisitCustomerLinkRepository;
import com.sairo.be.domain.visit.repository.VisitCustomerTimeSlotRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.PublicLinkIssuer;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class VisitCustomerLinkService {

  private static final String RESPONSE_PAGE = "/visit-responses";
  static final String RETENTION_RULE = "GUEST_INPUT_AFTER_APPROVAL_END";

  private final CoordinationAccess access;
  private final VisitCustomerLinkRepository linkRepository;
  private final VisitCustomerTimeSlotRepository slotRepository;
  private final PublicLinkIssuer linkIssuer;
  private final RetentionRuleLookup retentionRules;
  private final Clock clock;

  private final OfficeConsentRestriction consentRestriction;

  public VisitCustomerLinkService(
      CoordinationAccess access,
      VisitCustomerLinkRepository linkRepository,
      VisitCustomerTimeSlotRepository slotRepository,
      PublicLinkIssuer linkIssuer,
      RetentionRuleLookup retentionRules,
      Clock clock,
      OfficeConsentRestriction consentRestriction) {
    this.consentRestriction = consentRestriction;
    this.access = access;
    this.linkRepository = linkRepository;
    this.slotRepository = slotRepository;
    this.linkIssuer = linkIssuer;
    this.retentionRules = retentionRules;
    this.clock = clock;
  }

  private record Issued(VisitCustomerLink link, PublicLinkIssuer.IssuedLink issued) {}

  @Transactional
  public CustomerLinkIssueResponse issue(StaffPrincipal principal, Long coordinationId) {
    consentRestriction.requireWriteAllowed(principal.officeId(), NEW_VISIT_LINK);
    VisitCoordination coordination = access.lock(principal, coordinationId);
    if (coordination.getCustomerId() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    requireIssuable(coordination);
    if (linkRepository.findFirstByCoordinationIdAndRevokedAtIsNull(coordinationId).isPresent()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Issued created = create(coordination, clock.instant(), null);
    VisitCustomerLink link = created.link();
    return new CustomerLinkIssueResponse(
        link.getId(),
        created.issued().token(),
        created.issued().url(),
        TimeRules.toDisplayOffset(link.getIssuedAt()),
        TimeRules.toDisplayOffset(link.getExpiresAt()));
  }

  @Transactional
  public CustomerLinkReissueResponse reissue(StaffPrincipal principal, Long coordinationId) {
    VisitCoordination coordination = access.lock(principal, coordinationId);
    if (coordination.getCustomerId() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (coordination.getStatus() != CoordinationStatus.APPLYING) {
      requireIssuable(coordination);
    }
    VisitCustomerLink previous =
        linkRepository
            .findFirstByCoordinationIdAndRevokedAtIsNull(coordinationId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    Instant revokedAt = clock.instant();
    LocalDate retentionLimit = previous.getRetentionUntil();
    if (retentionLimit.isBefore(TimeRules.displayDate(revokedAt))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    previous.revoke(revokedAt);
    previous.shortenRetention(TimeRules.displayDate(revokedAt).plusDays(retentionDays()));
    linkRepository.saveAndFlush(previous);

    Issued created = create(coordination, revokedAt, retentionLimit);
    VisitCustomerLink link = created.link();
    link.inheritResponse(previous);
    linkRepository.saveAndFlush(link);
    carryOverSlots(previous, link);
    return new CustomerLinkReissueResponse(
        link.getId(),
        created.issued().token(),
        created.issued().url(),
        TimeRules.toDisplayOffset(link.getIssuedAt()),
        TimeRules.toDisplayOffset(link.getExpiresAt()));
  }

  private void requireIssuable(VisitCoordination coordination) {
    if (!coordination.getStatus().acceptsCustomerResponse()
        && coordination.getStatus() != CoordinationStatus.CONFIRMED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private Issued create(VisitCoordination coordination, Instant now, LocalDate retentionLimit) {
    Instant periodEnd = TimeRules.endOfDisplayDayExclusive(coordination.getPeriodEndDate());
    if (!periodEnd.isAfter(now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant expiresAt = CustomerLinkExpiry.expiresAt(now, coordination.getPeriodStartDate());
    if (periodEnd.isBefore(expiresAt)) {
      expiresAt = periodEnd;
    }
    LocalDate retentionUntil = TimeRules.displayDate(expiresAt).plusDays(retentionDays());
    if (retentionLimit != null && retentionLimit.isBefore(retentionUntil)) {
      retentionUntil = retentionLimit;
      Instant retentionEnd = TimeRules.endOfDisplayDayExclusive(retentionUntil);
      if (retentionEnd.isBefore(expiresAt)) {
        expiresAt = retentionEnd;
      }
    }
    VisitCustomerLink saved =
        linkRepository.saveAndFlush(
            VisitCustomerLink.issue(
                coordination.getId(), placeholderHash(), now, expiresAt, retentionUntil));
    PublicLinkIssuer.IssuedLink issued = linkIssuer.issue(saved.getId(), now, RESPONSE_PAGE);
    saved.bindToken(issued.tokenHash());
    return new Issued(linkRepository.saveAndFlush(saved), issued);
  }

  private void carryOverSlots(VisitCustomerLink previous, VisitCustomerLink next) {
    if (previous.getResponseVersion() == 0) {
      return;
    }
    List<VisitCustomerTimeSlot> slots =
        slotRepository.findByCustomerLinkIdAndResponseVersionOrderByStartsAtAscIdAsc(
            previous.getId(), previous.getResponseVersion());
    for (VisitCustomerTimeSlot slot : slots) {
      slotRepository.save(
          VisitCustomerTimeSlot.of(
              next.getId(), next.getResponseVersion(), slot.getStartsAt(), slot.getEndsAt()));
    }
    slotRepository.flush();
  }

  private int retentionDays() {
    return retentionRules
        .retentionDays(RETENTION_RULE)
        .orElseThrow(() -> new IllegalStateException("비회원 링크 입력 데이터 보관 규칙이 없습니다."));
  }

  private static String placeholderHash() {
    return HmacSupport.sha256Hex("pending:" + UUID.randomUUID());
  }
}
