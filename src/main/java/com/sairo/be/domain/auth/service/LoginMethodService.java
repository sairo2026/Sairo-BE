package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.dto.request.LinkEmailRequest;
import com.sairo.be.domain.auth.dto.response.LoginMethodLinkResponse;
import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.PasswordResetTokenRepository;
import com.sairo.be.domain.auth.service.AccountMergeTicketService.MergeTicket;
import com.sairo.be.domain.legal.service.KakaoUnlinkEventService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.security.SignedTicketService.IssuedTicket;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.security.TicketType;
import com.sairo.be.global.security.VerifiedTicket;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TimeRules;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class LoginMethodService {

  private static final String REASON_OWN_KAKAO_LINKED = "OWN_KAKAO_LINKED";
  static final String EMAIL_MERGE_OFFER_ATTRIBUTE = "ACCOUNT_MERGE_EMAIL_OFFER";

  private final AppUserRepository appUserRepository;
  private final UnusedAccountMergeService unusedAccountMerge;
  private final AccountMergeTicketService mergeTickets;
  private final PasswordResetTokenRepository passwordResetTokens;
  private final AdvisoryLock advisoryLock;
  private final SignedTicketService ticketService;
  private final PasswordPolicy passwordPolicy;
  private final PasswordHasher passwordHasher;
  private final StepUpState stepUpState;
  private final KakaoUnlinkEventService kakaoUnlinkEventService;
  private final AppLoginCodeRepository appLoginCodeRepository;
  private final SessionEpoch sessionEpoch;
  private final Clock clock;

  public LoginMethodService(
      AppUserRepository appUserRepository,
      UnusedAccountMergeService unusedAccountMerge,
      AccountMergeTicketService mergeTickets,
      PasswordResetTokenRepository passwordResetTokens,
      AdvisoryLock advisoryLock,
      SignedTicketService ticketService,
      PasswordPolicy passwordPolicy,
      PasswordHasher passwordHasher,
      StepUpState stepUpState,
      KakaoUnlinkEventService kakaoUnlinkEventService,
      AppLoginCodeRepository appLoginCodeRepository,
      SessionEpoch sessionEpoch,
      Clock clock) {
    this.appUserRepository = appUserRepository;
    this.unusedAccountMerge = unusedAccountMerge;
    this.mergeTickets = mergeTickets;
    this.passwordResetTokens = passwordResetTokens;
    this.advisoryLock = advisoryLock;
    this.ticketService = ticketService;
    this.passwordPolicy = passwordPolicy;
    this.passwordHasher = passwordHasher;
    this.stepUpState = stepUpState;
    this.kakaoUnlinkEventService = kakaoUnlinkEventService;
    this.appLoginCodeRepository = appLoginCodeRepository;
    this.sessionEpoch = sessionEpoch;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public void requireEmailLinkable(Long userId) {
    if (activeUser(userId).hasEmailLogin()) {
      throw new BusinessException(ErrorCode.EMAIL_ALREADY_REGISTERED);
    }
  }

  @Transactional(readOnly = true)
  public void requireKakaoLinkable(Long userId, HttpSession session) {
    stepUpState.require(session);
    if (activeUser(userId).hasKakaoLogin()) {
      throw ownKakaoLinked();
    }
  }

  @Transactional
  public LoginMethodLinkResponse linkEmail(
      Long userId, LinkEmailRequest request, HttpSession session) {
    stepUpState.require(session);
    passwordPolicy.validateNewPassword("password", request.password());
    VerifiedTicket ticket =
        ticketService.verify(
            request.verifiedEmailTicket(), TicketType.EMAIL, EmailVerificationPurpose.LINK.name());
    if (!userId.equals(ticket.userId())) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    Long locked = null;
    if (unusedAccountMerge.isEnabled()) {
      locked = appUserRepository.findIdByEmail(ticket.subject()).orElse(null);
      unusedAccountMerge.lockAccounts(userId, locked);
    } else {
      advisoryLock.lockForTransaction("password-reset:" + userId);
    }
    AppUser user = activeUser(userId);
    if (user.hasEmailLogin()) {
      throw new BusinessException(ErrorCode.EMAIL_ALREADY_REGISTERED);
    }
    Long holder = appUserRepository.findIdByEmail(ticket.subject()).orElse(null);
    if (holder != null) {
      AppUser other =
          unusedAccountMerge.requireClosable(locked, holder, ErrorCode.EMAIL_ALREADY_REGISTERED);
      String offer = ticket.ticketId() + ":" + holder;
      if (!Boolean.TRUE.equals(request.mergeUnusedAccount())
          || !offer.equals(session.getAttribute(EMAIL_MERGE_OFFER_ATTRIBUTE))) {
        session.setAttribute(EMAIL_MERGE_OFFER_ATTRIBUTE, offer);
        throw unusedAccountMerge.consentRequired(
            other, ErrorCode.EMAIL_ALREADY_REGISTERED, Map.of());
      }
      unusedAccountMerge.close(userId, other);
      session.removeAttribute(EMAIL_MERGE_OFFER_ATTRIBUTE);
    }
    try {
      user.linkEmail(ticket.subject(), passwordHasher.hash(request.password()), clock.instant());
      appUserRepository.flush();
    } catch (DataIntegrityViolationException e) {
      throw new BusinessException(ErrorCode.EMAIL_ALREADY_REGISTERED);
    }
    passwordResetTokens.supersedeActive(userId, clock.instant());
    ticketService.consume(ticket);
    stepUpState.consume(session);
    return new LoginMethodLinkResponse("EMAIL", true);
  }

  @Transactional
  public LoginMethodLinkResponse linkKakao(Long userId, String providerKey, HttpSession session) {
    stepUpState.require(session);
    Long locked = null;
    if (unusedAccountMerge.isEnabled()) {
      locked = kakaoHolder(providerKey, userId);
      unusedAccountMerge.lockAccounts(userId, locked);
    }
    AppUser user = activeUser(userId);
    if (user.hasKakaoLogin()) {
      throw ownKakaoLinked();
    }
    Long holder = kakaoHolder(providerKey, userId);
    if (holder != null) {
      AppUser other =
          unusedAccountMerge.requireClosable(locked, holder, ErrorCode.KAKAO_ALREADY_LINKED);
      IssuedTicket ticket = mergeTickets.issue(session, userId, providerKey, holder);
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("mergeTicket", ticket.token());
      details.put("mergeTicketExpiresAt", TimeRules.toDisplayOffset(ticket.expiresAt()));
      throw unusedAccountMerge.consentRequired(other, ErrorCode.KAKAO_ALREADY_LINKED, details);
    }
    return saveKakaoLink(user, providerKey, session);
  }

  @Transactional
  public LoginMethodLinkResponse mergeKakao(Long userId, String mergeTicket, HttpSession session) {
    if (!unusedAccountMerge.isEnabled()) {
      requireKakaoLinkable(userId, session);
      throw new BusinessException(ErrorCode.KAKAO_ALREADY_LINKED);
    }
    MergeTicket ticket = mergeTickets.verify(mergeTicket, session, userId);
    stepUpState.require(session);
    unusedAccountMerge.lockAccounts(userId, ticket.closingUserId());
    mergeTickets.consume(ticket);
    AppUser user = activeUser(userId);
    if (user.hasKakaoLogin()) {
      throw ownKakaoLinked();
    }
    if (!ticket.closingUserId().equals(kakaoHolder(ticket.providerKey(), userId))) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    unusedAccountMerge.close(
        userId,
        unusedAccountMerge.requireClosable(
            ticket.closingUserId(), ticket.closingUserId(), ErrorCode.KAKAO_ALREADY_LINKED));
    return saveKakaoLink(user, ticket.providerKey(), session);
  }

  private LoginMethodLinkResponse saveKakaoLink(
      AppUser user, String providerKey, HttpSession session) {
    try {
      user.linkKakao(providerKey, clock.instant());
      appUserRepository.flush();
    } catch (DataIntegrityViolationException e) {
      throw new BusinessException(ErrorCode.KAKAO_ALREADY_LINKED);
    }
    stepUpState.consume(session);
    return new LoginMethodLinkResponse("KAKAO", true);
  }

  @Transactional
  public void unlink(Long userId, String method, HttpSession session) {
    stepUpState.require(session);
    advisoryLock.lockForTransaction("password-reset:" + userId);
    AppUser user =
        appUserRepository
            .findForUpdate(userId)
            .filter(AppUser::isActive)
            .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
    switch (method) {
      case "email" -> {
        if (!user.hasEmailLogin()) {
          throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (!user.hasKakaoLogin()) {
          throw new BusinessException(ErrorCode.LAST_LOGIN_METHOD);
        }
        user.unlinkEmail();
        appUserRepository.flush();
        passwordResetTokens.supersedeActive(userId, clock.instant());
      }
      case "kakao" -> {
        if (!user.hasKakaoLogin()) {
          throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (!user.hasEmailLogin()) {
          throw new BusinessException(ErrorCode.LAST_LOGIN_METHOD);
        }
        kakaoUnlinkEventService.enqueueOutbound(userId, user.getKakaoProviderKey());
        user.unlinkKakao();
        sessionEpoch.advance(userId);
        appLoginCodeRepository.purgeAll(userId);
      }
      default -> throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    stepUpState.consume(session);
  }

  private Long kakaoHolder(String providerKey, Long userId) {
    return appUserRepository
        .findIdByKakaoProviderKey(providerKey)
        .filter(id -> !id.equals(userId))
        .orElse(null);
  }

  private static BusinessException ownKakaoLinked() {
    return BusinessException.withDetails(
        ErrorCode.KAKAO_ALREADY_LINKED, Map.of("reason", REASON_OWN_KAKAO_LINKED));
  }

  private AppUser activeUser(Long userId) {
    return appUserRepository
        .findById(userId)
        .filter(AppUser::isActive)
        .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
  }
}
