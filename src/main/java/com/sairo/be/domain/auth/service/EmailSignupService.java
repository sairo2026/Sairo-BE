package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.dto.request.SignupEmailRequest;
import com.sairo.be.domain.auth.entity.AccountStatus;
import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.entity.AuthMethod;
import com.sairo.be.domain.auth.entity.ConsentPath;
import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog.LegalNotice;
import com.sairo.be.domain.legal.service.LegalNoticeService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.TicketType;
import com.sairo.be.global.security.VerifiedTicket;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.web.ClientRequestInfo;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class EmailSignupService {

  public static final int DISPLAY_NAME_MAX = 50;

  private final AppUserRepository appUserRepository;
  private final SignedTicketService ticketService;
  private final SignupPhoneResolver phoneResolver;
  private final PasswordPolicy passwordPolicy;
  private final PasswordHasher passwordHasher;
  private final TermsAgreementService termsAgreementService;
  private final LegalNoticeService legalNoticeService;
  private final LoginHistoryService loginHistoryService;
  private final MemberPrincipalFactory principalFactory;
  private final RequestRateLimiter rateLimiter;
  private final Clock clock;

  public EmailSignupService(
      AppUserRepository appUserRepository,
      SignedTicketService ticketService,
      SignupPhoneResolver phoneResolver,
      PasswordPolicy passwordPolicy,
      PasswordHasher passwordHasher,
      TermsAgreementService termsAgreementService,
      LegalNoticeService legalNoticeService,
      LoginHistoryService loginHistoryService,
      MemberPrincipalFactory principalFactory,
      RequestRateLimiter rateLimiter,
      Clock clock) {
    this.appUserRepository = appUserRepository;
    this.ticketService = ticketService;
    this.phoneResolver = phoneResolver;
    this.passwordPolicy = passwordPolicy;
    this.passwordHasher = passwordHasher;
    this.termsAgreementService = termsAgreementService;
    this.legalNoticeService = legalNoticeService;
    this.loginHistoryService = loginHistoryService;
    this.principalFactory = principalFactory;
    this.rateLimiter = rateLimiter;
    this.clock = clock;
  }

  @Transactional
  public StaffPrincipal signup(SignupEmailRequest request, ClientRequestInfo client) {
    rateLimiter.hit(AuthRateLimits.SIGNUP_IP, client.ipAddress());
    String displayName =
        InputRules.requireText("displayName", request.displayName(), 1, DISPLAY_NAME_MAX);
    passwordPolicy.validateNewPassword("password", request.password());

    VerifiedTicket emailTicket =
        ticketService.verify(
            request.verifiedEmailTicket(),
            TicketType.EMAIL,
            EmailVerificationPurpose.SIGNUP.name());
    SignupPhoneResolver.ResolvedPhone phone =
        phoneResolver.resolve(request.phone(), request.verifiedPhoneTicket());
    String email = emailTicket.subject();

    if (appUserRepository.existsByEmail(email)) {
      throw new BusinessException(ErrorCode.EMAIL_ALREADY_REGISTERED);
    }
    if (phone.verified()
        && appUserRepository.existsByPhoneAndPhoneVerifiedAtIsNotNullAndAccountStatus(
            phone.value(), AccountStatus.ACTIVE)) {
      throw new BusinessException(ErrorCode.PHONE_ALREADY_REGISTERED);
    }
    List<TermsVersionView> accepted =
        termsAgreementService.validateSignupAgreements(request.agreedTerms(), true);
    LegalNotice legalNotice =
        legalNoticeService.requireMatch(LegalNoticeRoute.SIGNUP, request.legalNoticeConfirmation());

    Instant now = clock.instant();
    AppUser user;
    try {
      user =
          appUserRepository.saveAndFlush(
              AppUser.registerWithEmail(
                  email,
                  passwordHasher.hash(request.password()),
                  displayName,
                  phone.value(),
                  now,
                  phone.verified() ? now : null,
                  now));
    } catch (DataIntegrityViolationException e) {
      throw duplicateOf(e);
    }
    legalNoticeService.record(user.getId(), legalNotice, null);
    ticketService.consume(emailTicket);
    phoneResolver.consume(phone);
    user.recordSignupPrivacyVersion(termsAgreementService.publishedPrivacyVersion());
    termsAgreementService.recordSignupAgreements(
        user.getId(), accepted, ConsentPath.SIGNUP_EMAIL, now, true);
    loginHistoryService.record(user.getId(), AuthMethod.EMAIL, client);
    return principalFactory.create(user);
  }

  private BusinessException duplicateOf(DataIntegrityViolationException e) {
    String message = e.getMostSpecificCause().getMessage();
    if (message != null && message.contains("uq_app_user_verified_phone")) {
      return new BusinessException(ErrorCode.PHONE_ALREADY_REGISTERED);
    }
    return new BusinessException(ErrorCode.EMAIL_ALREADY_REGISTERED);
  }
}
