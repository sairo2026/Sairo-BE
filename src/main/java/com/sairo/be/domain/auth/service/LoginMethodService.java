package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.dto.request.LinkEmailRequest;
import com.sairo.be.domain.auth.dto.response.LoginMethodLinkResponse;
import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.PasswordResetTokenRepository;
import com.sairo.be.domain.legal.service.KakaoUnlinkEventService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.security.TicketType;
import com.sairo.be.global.security.VerifiedTicket;
import com.sairo.be.global.support.AdvisoryLock;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class LoginMethodService {

  private final AppUserRepository appUserRepository;
  private final UnusedAccountMergeService unusedAccountMerge;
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
      throw new BusinessException(ErrorCode.KAKAO_ALREADY_LINKED);
    }
  }

  @Transactional
  public LoginMethodLinkResponse linkEmail(
      Long userId, LinkEmailRequest request, HttpSession session) {
    stepUpState.require(session);
    advisoryLock.lockForTransaction("password-reset:" + userId);
    AppUser user = activeUser(userId);
    passwordPolicy.validateNewPassword("password", request.password());
    VerifiedTicket ticket =
        ticketService.verify(
            request.verifiedEmailTicket(), TicketType.EMAIL, EmailVerificationPurpose.LINK.name());
    if (!userId.equals(ticket.userId())) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    if (user.hasEmailLogin()) {
      throw new BusinessException(ErrorCode.EMAIL_ALREADY_REGISTERED);
    }
    appUserRepository
        .findIdByEmail(ticket.subject())
        .ifPresent(
            other ->
                unusedAccountMerge.closeForEmail(
                    userId, other, Boolean.TRUE.equals(request.mergeUnusedAccount())));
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
  public LoginMethodLinkResponse linkKakao(
      Long userId, String providerKey, boolean mergeUnusedAccount, HttpSession session) {
    stepUpState.require(session);
    AppUser user = activeUser(userId);
    if (user.hasKakaoLogin()) {
      throw new BusinessException(ErrorCode.KAKAO_ALREADY_LINKED);
    }
    appUserRepository
        .findByKakaoProviderKey(providerKey)
        .map(AppUser::getId)
        .filter(other -> !other.equals(userId))
        .ifPresent(other -> unusedAccountMerge.closeForKakao(userId, other, mergeUnusedAccount));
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

  private AppUser activeUser(Long userId) {
    return appUserRepository
        .findById(userId)
        .filter(AppUser::isActive)
        .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
  }
}
