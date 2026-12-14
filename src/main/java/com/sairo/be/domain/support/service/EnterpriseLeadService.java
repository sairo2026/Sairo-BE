package com.sairo.be.domain.support.service;

import com.sairo.be.domain.support.dto.response.EnterpriseLeadCreateResponse;
import com.sairo.be.domain.support.dto.response.EnterpriseLeadNoticeResponse;
import com.sairo.be.domain.support.dto.response.EnterpriseLeadStatusResponse;
import com.sairo.be.domain.support.dto.response.EnterpriseQuoteDecisionResponse;
import com.sairo.be.domain.support.entity.EnterpriseLead;
import com.sairo.be.domain.support.entity.EnterpriseLeadStatusHistory;
import com.sairo.be.domain.support.entity.EnterpriseQuote;
import com.sairo.be.domain.support.entity.LeadStatus;
import com.sairo.be.domain.support.mapper.EnterpriseLeadMapper;
import com.sairo.be.domain.support.repository.EnterpriseLeadRepository;
import com.sairo.be.domain.support.repository.EnterpriseLeadStatusHistoryRepository;
import com.sairo.be.domain.support.repository.EnterpriseQuoteAcceptanceRepository;
import com.sairo.be.domain.support.repository.EnterpriseQuoteRepository;
import com.sairo.be.domain.support.service.EnterpriseLeadParser.QuoteAcknowledgement;
import com.sairo.be.domain.support.service.EnterpriseQuoteTerms.Disclosure;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.SecurityProperties;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.TokenGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class EnterpriseLeadService {

  static final int TRACKING_KEY_BYTES = 32;
  static final int TRACKING_KEY_MAX_LENGTH = 200;

  private final EnterpriseLeadRepository leadRepository;
  private final EnterpriseQuoteRepository quoteRepository;
  private final EnterpriseQuoteAcceptanceRepository acceptanceRepository;
  private final EnterpriseLeadStatusHistoryRepository historyRepository;
  private final TokenGenerator tokenGenerator;
  private final RequestRateLimiter rateLimiter;
  private final Clock clock;
  private final EnterpriseLeadNotificationService notifications;
  private final SecurityProperties securityProperties;
  private final AdvisoryLock advisoryLock;
  private final boolean intakeEnabled;
  private final boolean quoteAcceptanceEnabled;

  public EnterpriseLeadService(
      EnterpriseLeadRepository leadRepository,
      EnterpriseQuoteRepository quoteRepository,
      EnterpriseQuoteAcceptanceRepository acceptanceRepository,
      EnterpriseLeadStatusHistoryRepository historyRepository,
      TokenGenerator tokenGenerator,
      RequestRateLimiter rateLimiter,
      Clock clock,
      EnterpriseLeadNotificationService notifications,
      SecurityProperties securityProperties,
      AdvisoryLock advisoryLock,
      @Value("${sairo.support.enterprise-lead-intake-enabled:true}") boolean intakeEnabled,
      @Value("${sairo.support.enterprise-quote-acceptance-enabled:false}")
          boolean quoteAcceptanceEnabled) {
    this.leadRepository = leadRepository;
    this.quoteRepository = quoteRepository;
    this.acceptanceRepository = acceptanceRepository;
    this.historyRepository = historyRepository;
    this.tokenGenerator = tokenGenerator;
    this.rateLimiter = rateLimiter;
    this.clock = clock;
    this.notifications = notifications;
    this.securityProperties = securityProperties;
    this.advisoryLock = advisoryLock;
    this.intakeEnabled = intakeEnabled;
    this.quoteAcceptanceEnabled = quoteAcceptanceEnabled;
  }

  @Transactional
  public EnterpriseLeadCreateResponse create(
      JsonNode body, String clientIp, String idempotencyKey) {
    if (idempotencyKey == null) {
      requireIntakeOpen();
    }
    rateLimiter.hit(SupportRateLimits.ENTERPRISE_LEAD_CREATE_IP, clientIp);
    EnterpriseLeadParser.LeadInput input = EnterpriseLeadParser.parse(body);
    EnterpriseLeadParser.Acknowledgement acknowledgement =
        EnterpriseLeadParser.requiredAcknowledgement(body);
    if (idempotencyKey == null) {
      requireCurrentNotice(acknowledgement);
    }
    String trackingKey =
        idempotencyKey == null
            ? tokenGenerator.randomToken(TRACKING_KEY_BYTES)
            : trackingKeyForSubmission(idempotencyKey);
    String trackingKeyHash = HmacSupport.sha256Hex(trackingKey);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    if (idempotencyKey != null) {
      advisoryLock.lockForTransaction("enterprise-lead-submission:" + trackingKeyHash);
      var existing = leadRepository.findByTrackingKeyHash(trackingKeyHash);
      if (existing.isPresent()) {
        EnterpriseLead lead = existing.get();
        if (!now.isBefore(lead.getCreatedAt().plus(IdempotentRequests.RETENTION))
            || !input.equals(asInput(lead))
            || !acknowledgement.version().equals(lead.getPrivacyNoticeVersion())
            || !acknowledgement.hash().equals(lead.getPrivacyNoticeSha256())) {
          throw invalidIdempotencyKey(
              FieldErrorCode.NOT_ALLOWED, "같은 멱등 키는 24시간 이내의 같은 문의에만 사용할 수 있습니다.");
        }
        return EnterpriseLeadMapper.toCreate(lead, trackingKey);
      }
      requireIntakeOpen();
      requireCurrentNotice(acknowledgement);
    }
    EnterpriseLead lead =
        leadRepository.saveAndFlush(
            EnterpriseLead.receive(
                input.companyName(),
                input.contactName(),
                input.contactEmail(),
                input.contactPhone(),
                input.branchCount(),
                input.expectedSeats(),
                input.migrationNeeded(),
                input.content(),
                trackingKeyHash,
                EnterpriseLeadNotice.CODE,
                acknowledgement.version(),
                acknowledgement.hash(),
                now));
    historyRepository.save(EnterpriseLeadStatusHistory.received(lead.getId(), now));
    notifications.enqueue(lead.getId());
    return EnterpriseLeadMapper.toCreate(lead, trackingKey);
  }

  private void requireIntakeOpen() {
    if (!intakeEnabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private static void requireCurrentNotice(EnterpriseLeadParser.Acknowledgement acknowledgement) {
    if (!EnterpriseLeadNotice.VERSION.equals(acknowledgement.version())
        || !EnterpriseLeadNotice.SHA256.equals(acknowledgement.hash())) {
      throw new BusinessException(ErrorCode.NOTICE_VERSION_CHANGED);
    }
  }

  public EnterpriseLeadNoticeResponse notice() {
    return new EnterpriseLeadNoticeResponse(
        EnterpriseLeadNotice.CODE,
        EnterpriseLeadNotice.VERSION,
        EnterpriseLeadNotice.STATUS,
        EnterpriseLeadNotice.TEXT,
        EnterpriseLeadNotice.SHA256,
        intakeEnabled);
  }

  private String trackingKeyForSubmission(String key) {
    UUID uuid;
    try {
      uuid = UUID.fromString(key);
    } catch (IllegalArgumentException e) {
      throw invalidIdempotencyKey(FieldErrorCode.INVALID_FORMAT, "멱등 키는 표준 UUID v4여야 합니다.");
    }
    if (!uuid.toString().equalsIgnoreCase(key) || uuid.version() != 4 || uuid.variant() != 2) {
      throw invalidIdempotencyKey(FieldErrorCode.INVALID_FORMAT, "멱등 키는 표준 UUID v4여야 합니다.");
    }
    return HmacSupport.hmacBase64Url(
        securityProperties.ticketSecret(), "enterprise-lead-tracking:v1:" + uuid);
  }

  private static EnterpriseLeadParser.LeadInput asInput(EnterpriseLead lead) {
    return new EnterpriseLeadParser.LeadInput(
        lead.getCompanyName(),
        lead.getContactName(),
        lead.getContactEmail(),
        lead.getContactPhone(),
        lead.getBranchCount(),
        lead.getExpectedSeats(),
        lead.isMigrationNeeded(),
        lead.getContent());
  }

  private static BusinessException invalidIdempotencyKey(FieldErrorCode reason, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(new FieldErrorItem(IdempotentRequests.HEADER, reason, message)));
  }

  @Transactional(readOnly = true)
  public EnterpriseLeadStatusResponse status(Long leadId, String trackingKey, String clientIp) {
    throttle(leadId, clientIp);
    EnterpriseLead lead =
        leadRepository
            .findById(leadId)
            .filter(found -> matches(found, trackingKey))
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    EnterpriseQuote latest =
        quoteRepository.findFirstByLeadIdOrderByVersionNoDesc(leadId).orElse(null);
    Disclosure disclosure =
        quoteAcceptanceEnabled
                && lead.getStatus() == LeadStatus.QUOTED
                && latest != null
                && !latest.isSuperseded()
                && !latest.hasResponse()
                && !latest.isExpiredAt(clock.instant())
            ? EnterpriseQuoteTerms.describe(latest)
            : null;
    return EnterpriseLeadMapper.toStatus(
        lead,
        latest,
        disclosure == null ? null : disclosure.terms(),
        disclosure == null ? null : disclosure.hash());
  }

  @Transactional
  public EnterpriseQuoteDecisionResponse accept(
      Long leadId, Long quoteId, String trackingKey, JsonNode body, String clientIp) {
    if (!quoteAcceptanceEnabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    QuoteAcknowledgement acknowledgement = EnterpriseLeadParser.requireQuoteAcknowledgement(body);
    LockedDecision locked = lockDecision(leadId, quoteId, trackingKey, clientIp);
    EnterpriseLead lead = locked.lead();
    EnterpriseQuote quote = locked.quote();
    if (quote.getAcceptedAt() != null) {
      return replay(lead, quote, acknowledgement);
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    requireDecidable(lead, quote, now);
    Disclosure disclosure = EnterpriseQuoteTerms.describe(quote);
    if (disclosure == null) {
      throw new BusinessException(ErrorCode.NOTICE_VERSION_CHANGED);
    }
    requireMatchingAcknowledgement(quote, acknowledgement, disclosure.hash());
    quote.accept(now);
    lead.customerAccepted(now);
    historyRepository.save(EnterpriseLeadStatusHistory.quoteAccepted(leadId, quoteId, now));
    EnterpriseQuoteDecisionResponse response = saveDecision(lead, quote);
    acceptanceRepository.record(
        quoteId, disclosure.terms().copyVersion(), disclosure.hash(), now, response.version());
    return response;
  }

  @Transactional
  public EnterpriseQuoteDecisionResponse reject(
      Long leadId, Long quoteId, String trackingKey, JsonNode body, String clientIp) {
    EnterpriseLeadParser.requireEmptyBody(body);
    LockedDecision locked = lockDecision(leadId, quoteId, trackingKey, clientIp);
    Instant now = clock.instant();
    requireDecidable(locked.lead(), locked.quote(), now);
    locked.quote().reject(now);
    locked.lead().customerRejected(now);
    historyRepository.save(EnterpriseLeadStatusHistory.quoteRejected(leadId, quoteId, now));
    return saveDecision(locked.lead(), locked.quote());
  }

  private record LockedDecision(EnterpriseLead lead, EnterpriseQuote quote) {}

  private LockedDecision lockDecision(
      Long leadId, Long quoteId, String trackingKey, String clientIp) {
    throttle(leadId, clientIp);
    EnterpriseLead lead =
        leadRepository
            .findForUpdateById(leadId)
            .filter(found -> matches(found, trackingKey))
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    EnterpriseQuote quote =
        quoteRepository
            .findForUpdate(quoteId, leadId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return new LockedDecision(lead, quote);
  }

  private EnterpriseQuoteDecisionResponse saveDecision(EnterpriseLead lead, EnterpriseQuote quote) {
    quoteRepository.saveAndFlush(quote);
    EnterpriseLead saved = leadRepository.saveAndFlush(lead);
    return EnterpriseLeadMapper.toDecision(saved, quote);
  }

  private EnterpriseQuoteDecisionResponse replay(
      EnterpriseLead lead, EnterpriseQuote quote, QuoteAcknowledgement acknowledgement) {
    var receipt =
        acceptanceRepository
            .find(quote.getId())
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    requireMatchingAcknowledgement(quote, acknowledgement, receipt.termsHash());
    return new EnterpriseQuoteDecisionResponse(
        lead.getId(),
        LeadStatus.ACCEPTED.name(),
        quote.getId(),
        quote.getVersionNo(),
        TimeRules.toDisplayOffset(lead.getCreatedAt()),
        TimeRules.toDisplayOffset(receipt.acknowledgedAt()),
        receipt.leadDecisionVersion());
  }

  private static void requireMatchingAcknowledgement(
      EnterpriseQuote quote, QuoteAcknowledgement acknowledgement, String termsHash) {
    if (quote.getVersionNo() != acknowledgement.version()
        || !HmacSupport.constantTimeEquals(termsHash, acknowledgement.hash())) {
      throw new BusinessException(ErrorCode.NOTICE_VERSION_CHANGED);
    }
  }

  private void requireDecidable(EnterpriseLead lead, EnterpriseQuote quote, Instant now) {
    EnterpriseQuote latest =
        quoteRepository.findFirstByLeadIdOrderByVersionNoDesc(lead.getId()).orElse(null);
    if (quote.isSuperseded() || latest == null || !latest.getId().equals(quote.getId())) {
      throw new BusinessException(ErrorCode.QUOTE_SUPERSEDED);
    }
    if (lead.getStatus() != LeadStatus.QUOTED || quote.hasResponse()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (quote.isExpiredAt(now)) {
      throw new BusinessException(ErrorCode.QUOTE_EXPIRED);
    }
  }

  private void throttle(Long leadId, String clientIp) {
    rateLimiter.hit(SupportRateLimits.ENTERPRISE_LEAD_ACCESS_IP, clientIp);
    rateLimiter.hit(SupportRateLimits.ENTERPRISE_LEAD_ACCESS_LEAD, String.valueOf(leadId));
  }

  private boolean matches(EnterpriseLead lead, String trackingKey) {
    if (trackingKey == null
        || trackingKey.isBlank()
        || trackingKey.length() > TRACKING_KEY_MAX_LENGTH) {
      return false;
    }
    return HmacSupport.constantTimeEquals(
        lead.getTrackingKeyHash(), HmacSupport.sha256Hex(trackingKey));
  }
}
