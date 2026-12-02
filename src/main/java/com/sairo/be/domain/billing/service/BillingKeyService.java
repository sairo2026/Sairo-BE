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
  private final TermsAgreementRepository termsAgreementRepository;
  private final TermsCatalogService termsCatalogService;
  private final PaymentGateway paymentGateway;
  private final TextCipher billingKeyCipher;
  private final TokenGenerator tokenGenerator;
  private final StepUpState stepUpState;
  private final AdvisoryLock advisoryLock;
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
                  replacedKey);
            });
    if (registered == null) {
      try {
        paymentGateway.deleteBillingKey(issued.billingKey());
      } catch (RuntimeException e) {
        log.warn(
            "Discarding a billing key for a superseded customer failed. officeId={} reason={}",
            officeId,
            e.getClass().getSimpleName());
      }
      throw invalidCustomerKey();
    }
    stepUpState.consume(session);
    if (registered.replacedKey() != null) {
      deleteAtGateway(registered.replacedKey(), issued.billingKey(), officeId, "card_replaced");
    }
    return registered.response();
  }

  public void delete(StaffPrincipal principal, HttpSession session) {
    stepUpState.require(session);
    Long officeId = principal.officeId();
    String removedKey =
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
                return encrypted;
              }
              return null;
            });
    stepUpState.consume(session);
    if (removedKey != null) {
      deleteAtGateway(removedKey, null, officeId, "card_removed");
    }
  }

  /**
   * 더 쓰지 않는 빌링키를 결제대행사에서도 지운다. 카드 교체·해제는 이미 저장됐으므로 삭제에 실패해도 되돌리지 않고 경고만 남긴다. 결제대행사가 같은 빌링키를 다시 돌려준
   * 교체라면 지우지 않는다. 키 원문과 예외 메시지는 남기지 않는다.
   *
   * <p>삭제가 확인되면 이전 키 암호문을 비운다. 청구 대사는 주문 번호로, 취소는 결제 키로 조회하므로 이전 빌링키를 다시 읽는 곳이 없고, 지운 키는 결제대행사에서도 더
   * 쓸 수 없다. 삭제에 실패하면 나중에 다시 지울 수 있도록 암호문을 남긴다.
   */
  private void deleteAtGateway(
      String encryptedKey, String keyInUse, Long officeId, String trigger) {
    try {
      String billingKey = billingKeyCipher.decrypt(encryptedKey);
      if (!billingKey.equals(keyInUse)) {
        paymentGateway.deleteBillingKey(billingKey);
      }
    } catch (RuntimeException e) {
      log.warn(
          "이전 빌링키를 결제대행사에서 지우지 못했습니다. officeId={} trigger={} reason={}",
          officeId,
          trigger,
          e.getClass().getSimpleName());
      return;
    }
    forgetPreviousKey(encryptedKey, officeId, trigger);
  }

  /** 카드 교체·해제와 같은 잠금 아래에서, 이전 키 자리가 방금 지운 키일 때만 비운다. 비우지 못해도 교체·해제 결과는 유지한다. */
  private void forgetPreviousKey(String encryptedKey, Long officeId, String trigger) {
    try {
      transactionTemplate.executeWithoutResult(
          status -> {
            advisoryLock.lockForTransaction(lockKey(officeId));
            customerRepository
                .findByOfficeId(officeId)
                .ifPresent(
                    customer -> {
                      customer.forgetPreviousBillingKey(encryptedKey);
                      customerRepository.saveAndFlush(customer);
                    });
          });
    } catch (RuntimeException e) {
      log.warn(
          "결제대행사에서 지운 이전 빌링키 암호문을 비우지 못했습니다. officeId={} trigger={} reason={}",
          officeId,
          trigger,
          e.getClass().getSimpleName());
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

  private record Registered(BillingKeyRegisterResponse response, String replacedKey) {}

  private static String lockKey(Long officeId) {
    return "billing:customer:" + officeId;
  }
}
