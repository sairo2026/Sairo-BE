package com.sairo.be.domain.billing.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.auth.dto.response.ChangedTermsItem;
import com.sairo.be.domain.auth.entity.ConsentPath;
import com.sairo.be.domain.auth.entity.TermsAgreement;
import com.sairo.be.domain.auth.repository.TermsAgreementRepository;
import com.sairo.be.domain.billing.dto.request.BillingKeyRegisterRequest;
import com.sairo.be.domain.billing.dto.response.BillingKeyRegisterResponse;
import com.sairo.be.domain.billing.dto.response.BillingKeySessionResponse;
import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.legal.entity.TermsDisplayContext;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.PaymentGateway.BillingKeyIssueException;
import com.sairo.be.global.port.PaymentGateway.BillingKeyResult;
import com.sairo.be.global.port.PaymentGateway.PaymentGatewayUnavailableException;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.PgClientKeys;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.port.PgRoute;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.SecurityEventLog;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TokenGenerator;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class BillingKeyService {

  private final BillingContextService context;
  private final BillingCustomerRepository customerRepository;
  private final SubscriptionRepository subscriptionRepository;
  private final TermsAgreementRepository termsAgreementRepository;
  private final TermsCatalogService termsCatalogService;
  private final PaymentGatewayRouter paymentGatewayRouter;
  private final PgClientKeys clientKeys;
  private final LiveChargingGuard liveChargingGuard;
  private final TextCipher billingKeyCipher;
  private final TokenGenerator tokenGenerator;
  private final StepUpState stepUpState;
  private final AdvisoryLock advisoryLock;
  private final BillingKeyCleanup cleanup;
  private final BillingProperties properties;
  private final TransactionTemplate transactionTemplate;
  private final Clock clock;

  public BillingKeyService(
      BillingContextService context,
      BillingCustomerRepository customerRepository,
      SubscriptionRepository subscriptionRepository,
      TermsAgreementRepository termsAgreementRepository,
      TermsCatalogService termsCatalogService,
      PaymentGatewayRouter paymentGatewayRouter,
      PgClientKeys clientKeys,
      LiveChargingGuard liveChargingGuard,
      @Qualifier("billingKeyCipher") TextCipher billingKeyCipher,
      TokenGenerator tokenGenerator,
      StepUpState stepUpState,
      AdvisoryLock advisoryLock,
      BillingKeyCleanup cleanup,
      BillingProperties properties,
      TransactionTemplate transactionTemplate,
      Clock clock) {
    this.context = context;
    this.customerRepository = customerRepository;
    this.subscriptionRepository = subscriptionRepository;
    this.termsAgreementRepository = termsAgreementRepository;
    this.termsCatalogService = termsCatalogService;
    this.paymentGatewayRouter = paymentGatewayRouter;
    this.clientKeys = clientKeys;
    this.liveChargingGuard = liveChargingGuard;
    this.billingKeyCipher = billingKeyCipher;
    this.tokenGenerator = tokenGenerator;
    this.stepUpState = stepUpState;
    this.advisoryLock = advisoryLock;
    this.cleanup = cleanup;
    this.properties = properties;
    this.transactionTemplate = transactionTemplate;
    this.clock = clock;
  }

  public BillingKeySessionResponse openSession(StaffPrincipal principal, HttpSession session) {
    stepUpState.require(session);
    Long officeId = principal.officeId();
    liveChargingGuard.requireOfficeAllowed(officeId);
    String clientKey = currentClientKey();
    return transactionTemplate.execute(
        status -> {
          advisoryLock.lockForTransaction(lockKey(officeId));
          Instant now = clock.instant();
          Instant expiresAt = now.plus(properties.customerKeyTtl());
          BillingCustomer customer =
              customerRepository
                  .findByOfficeId(officeId)
                  .map(
                      existing -> {
                        if (existing.hasBillingKey()) {
                          existing.refreshKeyWindow(now, expiresAt);
                        } else {
                          existing.rotateCustomerKey(tokenGenerator.randomToken(), now, expiresAt);
                        }
                        return existing;
                      })
                  .orElseGet(
                      () ->
                          BillingCustomer.open(
                              officeId, tokenGenerator.randomToken(), now, expiresAt));
          customerRepository.saveAndFlush(customer);
          return new BillingKeySessionResponse(
              customer.getTossCustomerKey(), toDisplayOffset(expiresAt), clientKey);
        });
  }

  /** 세션 발급이나 결제사 호출 없이 현재 사무소와 카드 등록창의 설정만 확인한다. */
  ErrorCode registrationBlockedReason(Long officeId) {
    if (!liveChargingGuard.officeAllowed(officeId)) {
      return ErrorCode.FEATURE_NOT_OPEN;
    }
    return currentClientKey() == null ? ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE : null;
  }

  /** 신규 결제가 실제로 갈 환경의 공개 키. 라우팅이 막혀 있거나 키가 없으면 null이다. */
  private String currentClientKey() {
    PgRoute route = paymentGatewayRouter.forNewPayment();
    return route.isUsable() ? clientKeys.forEnvironment(route.provenance().environment()) : null;
  }

  public BillingKeyRegisterResponse register(
      StaffPrincipal principal, HttpSession session, BillingKeyRegisterRequest request) {
    stepUpState.require(session);
    Long officeId = principal.officeId();
    liveChargingGuard.requireOfficeAllowed(officeId);
    PgRoute route = paymentGatewayRouter.forNewPayment();
    if (!route.isUsable()) {
      throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    }
    AtomicReference<String> issuedKey = new AtomicReference<>();
    Registered registered;
    try {
      registered =
          cleanup.withOfficeLock(
              officeId, () -> registerLocked(principal, request, route, issuedKey));
    } catch (RuntimeException e) {
      if (issuedKey.get() != null) {
        cleanup.recoverIssued(officeId, issuedKey.get(), route.provenance());
      }
      throw e;
    }
    cleanup.deleteIfReady(registered.cleanupId(), officeId);
    if (registered.response() == null) {
      throw invalidCustomerKey();
    }
    stepUpState.consume(session);
    return registered.response();
  }

  private Registered registerLocked(
      StaffPrincipal principal,
      BillingKeyRegisterRequest request,
      PgRoute route,
      AtomicReference<String> issuedKey) {
    Long officeId = principal.officeId();
    TermsVersionView cardNotice = requireCardNoticeVersion(request.cardNoticeVersion());
    requireOpenSession(officeId, request.customerKey());
    subscriptionRepository
        .findIdByOfficeId(officeId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));

    BillingKeyResult issued;
    try {
      issued = route.gateway().issueBillingKey(request.authKey(), request.customerKey());
    } catch (PaymentGatewayUnavailableException e) {
      throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    } catch (BillingKeyIssueException e) {
      throw new BusinessException(ErrorCode.BILLING_KEY_ISSUE_FAILED);
    }
    issuedKey.set(issued.billingKey());
    if (properties.isCardIssuerBlocked(issued.cardIssuer())) {
      // 카드사 승인이 끝나지 않은 카드다. 방금 발급된 빌링키는 호출한 쪽의 정리 경로가 지운다.
      log.warn("승인 전 카드사의 카드 등록을 거절했다. officeId={}", officeId);
      throw new BusinessException(ErrorCode.CARD_ISSUER_NOT_SUPPORTED);
    }
    PgProvenance provenance = route.provenance().withReportedMerchant(issued.merchantId());
    if (provenance == null) {
      log.error(
          "빌링키 발급 응답의 상점이 설정된 상점과 달라 등록하지 않습니다. officeId={} reason=merchant_mismatch", officeId);
      SecurityEventLog.of(SecurityEventLog.Type.PG_MERCHANT_MISMATCH).officeId(officeId).log();
      throw new BusinessException(ErrorCode.BILLING_KEY_ISSUE_FAILED);
    }
    if (cleanup.isRetired(officeId, issued.billingKey())) {
      throw new BusinessException(ErrorCode.BILLING_KEY_ISSUE_FAILED);
    }
    String encrypted = billingKeyCipher.encrypt(issued.billingKey());
    String last4 = lastFourDigits(issued.maskedCardNumber());

    advisoryLock.lockForTransaction(lockKey(officeId));
    Instant now = clock.instant();
    BillingCustomer locked =
        customerRepository
            .findByOfficeId(officeId)
            .filter(found -> found.getTossCustomerKey().equals(request.customerKey()))
            .filter(found -> found.isKeyWindowOpen(now))
            .orElse(null);
    if (locked == null) {
      return new Registered(null, cleanup.enqueue(officeId, encrypted, provenance));
    }
    String replacedKey = locked.getBillingKeyEncrypted();
    PgProvenance replacedProvenance = locked.billingKeyProvenance();
    locked.registerBillingKey(encrypted, issued.cardIssuer(), last4, now, provenance);
    customerRepository.saveAndFlush(locked);
    if (cardNotice != null) {
      termsAgreementRepository.save(
          TermsAgreement.recordForOffice(
              principal.userId(),
              officeId,
              cardNotice.termsCode(),
              cardNotice.version(),
              true,
              ConsentPath.CARD_REGISTRATION,
              now));
    }
    touchSubscription(officeId, now);
    Subscription subscription = context.requireSubscription(officeId);
    return new Registered(
        new BillingKeyRegisterResponse(
            true, toDisplayOffset(now), toDisplayOffset(subscription.getFirstBillingScheduledAt())),
        replacedKey == null ? null : cleanup.enqueue(officeId, replacedKey, replacedProvenance));
  }

  public void delete(StaffPrincipal principal, HttpSession session) {
    stepUpState.require(session);
    Long officeId = principal.officeId();
    Long cleanupId = cleanup.withOfficeLock(officeId, () -> deleteLocked(officeId));
    stepUpState.consume(session);
    cleanup.deleteIfReady(cleanupId, officeId);
  }

  private Long deleteLocked(Long officeId) {
    advisoryLock.lockForTransaction(lockKey(officeId));
    BillingCustomer customer = customerRepository.findByOfficeId(officeId).orElse(null);
    if (customer == null || !customer.hasBillingKey()) {
      return null;
    }
    Instant now = clock.instant();
    String encrypted = customer.getBillingKeyEncrypted();
    PgProvenance provenance = customer.billingKeyProvenance();
    customer.clearBillingKey(now);
    customerRepository.saveAndFlush(customer);
    touchSubscription(officeId, now);
    return cleanup.enqueue(officeId, encrypted, provenance);
  }

  private void touchSubscription(Long officeId, Instant now) {
    if (subscriptionRepository.touchByOfficeId(officeId, now) == 0) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private TermsVersionView requireCardNoticeVersion(String submittedVersion) {
    List<TermsVersionView> inForce =
        termsCatalogService.findInForce(TermsDisplayContext.CARD_REGISTRATION);
    if (inForce.isEmpty()) {
      return null;
    }
    TermsVersionView current = inForce.get(0);
    if (!current.version().equals(submittedVersion)) {
      throw BusinessException.termsVersionChanged(
          List.of(
              new ChangedTermsItem(
                  current.termsCode(),
                  submittedVersion,
                  current.version(),
                  current.changeSummary(),
                  current.documentUrl())));
    }
    return current;
  }

  private void requireOpenSession(Long officeId, String submittedKey) {
    if (!customerRepository.existsByOfficeIdAndTossCustomerKeyAndCustomerKeyExpiresAtAfter(
        officeId, submittedKey, clock.instant())) {
      throw invalidCustomerKey();
    }
  }

  private static BusinessException invalidCustomerKey() {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(
            new FieldErrorItem(
                "customerKey",
                FieldErrorCode.INVALID_VALUE,
                "카드 등록 세션의 customerKey와 일치하지 않거나 만료되었습니다.")));
  }

  /**
   * 토스 마스킹 번호의 끝 네 자리를 가림표까지 그대로 돌려준다. 토스는 40482552****159*처럼 끝 네 자리 가운데 일부도 가려서 준다. 가림표를 버리고 숫자만
   * 모으면 다른 자리 숫자가 끝자리로 들어간다. 구분 기호만 빼고, 끝 네 자리에 확인할 수 있는 숫자가 하나도 없으면 비운다.
   */
  static String lastFourDigits(String maskedCardNumber) {
    if (maskedCardNumber == null) {
      return null;
    }
    String positions = maskedCardNumber.replaceAll("[^0-9*]", "");
    if (positions.length() < 4) {
      return null;
    }
    String lastFour = positions.substring(positions.length() - 4);
    return lastFour.chars().anyMatch(Character::isDigit) ? lastFour : null;
  }

  private record Registered(BillingKeyRegisterResponse response, Long cleanupId) {}

  static String lockKey(Long officeId) {
    return "billing:customer:" + officeId;
  }
}
