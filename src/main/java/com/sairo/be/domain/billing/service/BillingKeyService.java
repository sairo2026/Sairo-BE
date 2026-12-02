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
import com.sairo.be.domain.legal.entity.TermsDisplayContext;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.BillingKeyIssueException;
import com.sairo.be.global.port.PaymentGateway.BillingKeyResult;
import com.sairo.be.global.port.PaymentGateway.PaymentGatewayUnavailableException;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TokenGenerator;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class BillingKeyService {

  private final BillingContextService context;
  private final BillingCustomerRepository customerRepository;
  private final TermsAgreementRepository termsAgreementRepository;
  private final TermsCatalogService termsCatalogService;
  private final PaymentGateway paymentGateway;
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
      TermsAgreementRepository termsAgreementRepository,
      TermsCatalogService termsCatalogService,
      PaymentGateway paymentGateway,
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
    this.termsAgreementRepository = termsAgreementRepository;
    this.termsCatalogService = termsCatalogService;
    this.paymentGateway = paymentGateway;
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
              customer.getTossCustomerKey(), toDisplayOffset(expiresAt));
        });
  }

  public BillingKeyRegisterResponse register(
      StaffPrincipal principal, HttpSession session, BillingKeyRegisterRequest request) {
    return cleanup.withOfficeLease(
        principal.officeId(), () -> registerLocked(principal, session, request));
  }

  private BillingKeyRegisterResponse registerLocked(
      StaffPrincipal principal, HttpSession session, BillingKeyRegisterRequest request) {
    stepUpState.require(session);
    Long officeId = principal.officeId();
    TermsVersionView cardNotice = requireCardNoticeVersion(request.cardNoticeVersion());
    requireOpenSession(officeId, request.customerKey());
    context.requireSubscription(officeId);

    BillingKeyResult issued;
    try {
      issued = paymentGateway.issueBillingKey(request.authKey(), request.customerKey());
    } catch (PaymentGatewayUnavailableException e) {
      throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    } catch (BillingKeyIssueException e) {
      throw new BusinessException(ErrorCode.BILLING_KEY_ISSUE_FAILED);
    }
    String encrypted = billingKeyCipher.encrypt(issued.billingKey());
    String last4 = lastFourDigits(issued.maskedCardNumber());

    Registered registered =
        transactionTemplate.execute(
            status -> {
              advisoryLock.lockForTransaction(lockKey(officeId));
              Instant now = clock.instant();
              BillingCustomer locked =
                  customerRepository
                      .findByOfficeId(officeId)
                      .filter(found -> found.getTossCustomerKey().equals(request.customerKey()))
                      .orElse(null);
              if (locked == null) {
                return null;
              }
              String replacedKey = locked.getBillingKeyEncrypted();
              locked.registerBillingKey(encrypted, issued.cardIssuer(), last4, now);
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
              Subscription subscription = context.requireSubscription(officeId);
              subscription.markEventRecorded(now);
              return new Registered(
                  new BillingKeyRegisterResponse(
                      true,
                      toDisplayOffset(now),
                      toDisplayOffset(subscription.getFirstBillingScheduledAt())),
                  replacedKey == null ? null : cleanup.enqueue(officeId, replacedKey));
            });
    if (registered == null) {
      cleanup.delete(cleanup.enqueue(officeId, encrypted), officeId);
      throw invalidCustomerKey();
    }
    stepUpState.consume(session);
    if (registered.cleanupId() != null) {
      cleanup.delete(registered.cleanupId(), officeId);
    }
    return registered.response();
  }

  public void delete(StaffPrincipal principal, HttpSession session) {
    cleanup.withOfficeLease(
        principal.officeId(),
        () -> {
          deleteLocked(principal, session);
          return null;
        });
  }

  private void deleteLocked(StaffPrincipal principal, HttpSession session) {
    stepUpState.require(session);
    Long officeId = principal.officeId();
    Long cleanupId =
        transactionTemplate.execute(
            status -> {
              advisoryLock.lockForTransaction(lockKey(officeId));
              Optional<BillingCustomer> customer = customerRepository.findByOfficeId(officeId);
              if (customer.isPresent() && customer.get().hasBillingKey()) {
                Instant now = clock.instant();
                String encrypted = customer.get().getBillingKeyEncrypted();
                customer.get().clearBillingKey(now);
                customerRepository.saveAndFlush(customer.get());
                context.requireSubscription(officeId).markEventRecorded(now);
                return cleanup.enqueue(officeId, encrypted);
              }
              return null;
            });
    stepUpState.consume(session);
    if (cleanupId != null) {
      cleanup.delete(cleanupId, officeId);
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
    customerRepository
        .findByOfficeId(officeId)
        .filter(found -> found.getTossCustomerKey().equals(submittedKey))
        .filter(found -> found.isKeyWindowOpen(clock.instant()))
        .orElseThrow(BillingKeyService::invalidCustomerKey);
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
