package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.dto.response.EmailVerificationStatusResponse;
import com.sairo.be.domain.auth.dto.response.EmailVerifyResponse;
import com.sairo.be.domain.auth.dto.response.VerificationSendResponse;
import com.sairo.be.domain.auth.entity.AccountStatus;
import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.entity.EmailVerificationToken;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.EmailVerificationTokenRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.security.SignedTicketService.IssuedTicket;
import com.sairo.be.global.security.TicketType;
import com.sairo.be.global.security.access.LaunchAccess;
import com.sairo.be.global.support.ContactMasking;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Profile("!migrate")
@Service
public class EmailVerificationService {

  public static final Duration TICKET_VALIDITY = Duration.ofMinutes(10);
  static final Duration STATUS_TICKET_VALIDITY = Duration.ofHours(1);

  private final AppUserRepository appUserRepository;
  private static final String REASON_ALREADY_USED = "ALREADY_USED";
  private static final String REASON_REPLACED = "REPLACED";

  private final EmailVerificationTokenRepository tokenRepository;
  private final EmailVerificationTokenIssuer tokenIssuer;
  private final AuthMailComposer mailComposer;
  private final SignedTicketService ticketService;
  private final RequestRateLimiter rateLimiter;
  private final Clock clock;
  private final LaunchAccess launchAccess;
  private final AuthBackgroundTasks backgroundTasks;

  public EmailVerificationService(
      AppUserRepository appUserRepository,
      EmailVerificationTokenRepository tokenRepository,
      EmailVerificationTokenIssuer tokenIssuer,
      AuthMailComposer mailComposer,
      SignedTicketService ticketService,
      RequestRateLimiter rateLimiter,
      Clock clock,
      LaunchAccess launchAccess,
      AuthBackgroundTasks backgroundTasks) {
    this.appUserRepository = appUserRepository;
    this.tokenRepository = tokenRepository;
    this.tokenIssuer = tokenIssuer;
    this.mailComposer = mailComposer;
    this.ticketService = ticketService;
    this.rateLimiter = rateLimiter;
    this.clock = clock;
    this.launchAccess = launchAccess;
    this.backgroundTasks = backgroundTasks;
  }

  public static String normalizeEmail(String email) {
    return email.strip().toLowerCase(Locale.ROOT);
  }

  public VerificationSendResponse send(
      Long userId, EmailVerificationPurpose purpose, String rawEmail) {
    String email = normalizeEmail(rawEmail);
    limitSending(email);
    Instant expiresAt = clock.instant().plus(EmailVerificationToken.VALIDITY);
    String token = tokenIssuer.issue(userId, email, purpose);
    mailComposer.sendVerificationLink(email, purpose, token, expiresAt);
    return accepted(email, statusTicket(purpose, token));
  }

  private void limitSending(String email) {
    rateLimiter.hit(AuthRateLimits.EMAIL_SEND_INTERVAL, email);
    rateLimiter.hit(AuthRateLimits.EMAIL_SEND_HOURLY, email);
  }

  public VerificationSendResponse sendLink(Long userId, String rawEmail) {
    return send(userId, EmailVerificationPurpose.LINK, rawEmail);
  }

  private void sendRecoveryLink(String email, long latestIdWhenRequested) {
    if (appUserRepository.existsByEmailAndEmailVerifiedAtIsNotNullAndAccountStatus(
        email, AccountStatus.ACTIVE)) {
      tokenIssuer
          .issueRecovery(email, latestIdWhenRequested)
          .ifPresent(token -> sendCurrentSignupLink(email, token));
    }
  }

  private void sendCurrentSignupLink(String email, String token) {
    tokenRepository
        .findByTokenHash(HmacSupport.sha256Hex(token))
        .filter(stored -> stored.stateAt(clock.instant()) == EmailVerificationToken.State.PENDING)
        .ifPresentOrElse(
            stored -> sendSignupLink(email, token, stored.getExpiresAt()),
            () -> log.info("AUTH_BACKGROUND_STALE task=signup-email-link"));
  }

  private void sendSignupLink(String email, String token, Instant expiresAt) {
    try {
      mailComposer.sendVerificationLink(email, EmailVerificationPurpose.SIGNUP, token, expiresAt);
    } catch (MailDeliveryException e) {
      log.warn("가입·계정 복구 인증 메일 발송 실패 permanent={} code={}", e.isPermanent(), e.code());
    }
  }

  private static VerificationSendResponse accepted(String email, String statusTicket) {
    return new VerificationSendResponse(
        true,
        (int) AuthRateLimits.RESEND_INTERVAL.toSeconds(),
        statusTicket,
        ContactMasking.email(email));
  }

  @Transactional(readOnly = true)
  public EmailVerificationStatusResponse status(
      Long userId, String statusTicket, String token, String clientIp) {
    rateLimiter.hit(AuthRateLimits.EMAIL_STATUS_IP, clientIp);
    boolean byTicket = statusTicket != null && !statusTicket.isBlank();
    boolean byToken = token != null && !token.isBlank();
    if (byTicket == byToken) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  "statusTicket", FieldErrorCode.INVALID_VALUE, "상태 조회 값과 인증 토큰 중 하나만 보내야 합니다.")));
    }
    String tokenHash =
        byTicket
            ? ticketService.verify(statusTicket.strip(), TicketType.EMAIL_STATUS, null).subject()
            : HmacSupport.sha256Hex(token.strip());
    EmailVerificationToken stored =
        tokenRepository
            .findByTokenHash(tokenHash)
            .filter(
                found ->
                    found.getPurpose() == EmailVerificationPurpose.SIGNUP
                        || (userId != null && userId.equals(found.getUserId())))
            .orElseThrow(() -> new BusinessException(ErrorCode.TOKEN_INVALID));
    return new EmailVerificationStatusResponse(
        stored.stateAt(clock.instant()).name(), TimeRules.toDisplayOffset(stored.getExpiresAt()));
  }

  private String statusTicket(EmailVerificationPurpose purpose, String token) {
    return ticketService
        .issue(
            TicketType.EMAIL_STATUS,
            HmacSupport.sha256Hex(token),
            purpose.name(),
            null,
            STATUS_TICKET_VALIDITY)
        .token();
  }

  @Transactional
  public EmailVerifyResponse verifyLink(Long userId, String token, String clientIp) {
    return verify(userId, EmailVerificationPurpose.LINK, token, clientIp);
  }

  public VerificationSendResponse sendSignup(String rawEmail, String clientIp) {
    String email = normalizeEmail(rawEmail);
    try (AuthBackgroundTasks.Slot slot = backgroundTasks.reserve()) {
      rateLimiter.hit(AuthRateLimits.EMAIL_SEND_SIGNUP_IP_HOURLY, clientIp);
      limitSending(email);
      if (!launchAccess.availability().memberSignup()) {
        long latestId = tokenRepository.latestId();
        slot.run("signup-email-recovery", () -> sendRecoveryLink(email, latestId));
        return accepted(email, null);
      }
      String token = tokenIssuer.issue(null, email, EmailVerificationPurpose.SIGNUP);
      slot.run("signup-email-link", () -> sendCurrentSignupLink(email, token));
      return accepted(email, statusTicket(EmailVerificationPurpose.SIGNUP, token));
    }
  }

  @Transactional
  public EmailVerifyResponse verifySignup(String token, String clientIp) {
    return verify(null, EmailVerificationPurpose.SIGNUP, token, clientIp);
  }

  @Transactional
  public EmailVerifyResponse verify(
      Long userId, EmailVerificationPurpose purpose, String token, String clientIp) {
    rateLimiter.hit(AuthRateLimits.EMAIL_VERIFY_IP, clientIp);
    EmailVerificationToken stored =
        tokenRepository
            .findByTokenHash(HmacSupport.sha256Hex(token.strip()))
            .orElseThrow(() -> new BusinessException(ErrorCode.TOKEN_INVALID));
    if (stored.getPurpose() != purpose
        || (purpose != EmailVerificationPurpose.SIGNUP && !stored.getUserId().equals(userId))) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    if (!stored.isUsable()) {
      throw BusinessException.tokenInvalid(
          stored.getConsumedAt() != null ? REASON_ALREADY_USED : REASON_REPLACED, null);
    }
    if (stored.isExpiredAt(clock.instant())) {
      throw new BusinessException(ErrorCode.TOKEN_EXPIRED);
    }
    if (tokenRepository.consume(stored.getId(), clock.instant()) != 1) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    boolean signup = purpose == EmailVerificationPurpose.SIGNUP;
    IssuedTicket ticket =
        ticketService.issue(
            TicketType.EMAIL,
            stored.getEmail(),
            purpose.name(),
            signup ? null : userId,
            TICKET_VALIDITY);
    Boolean existingAccountFound =
        signup
            ? appUserRepository.existsByEmailAndAccountStatus(
                stored.getEmail(), AccountStatus.ACTIVE)
            : null;
    return new EmailVerifyResponse(ticket.token(), existingAccountFound, stored.getEmail());
  }
}
