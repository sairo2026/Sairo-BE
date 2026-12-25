package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.legal.service.GuestLinkConsentCatalog;
import com.sairo.be.domain.legal.service.GuestLinkConsentCatalog.Purpose;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.domain.visit.entity.ConsentGuestNoticeAck;
import com.sairo.be.domain.visit.repository.ConsentGuestNoticeAckRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 비회원 링크 필수 동의의 버전 검사와 기록이다. 기록은 호출한 저장과 같은 트랜잭션에서 남긴다. */
@Profile("!migrate")
@Component
public class GuestLinkConsentService {

  public record Verified(String termsCode, String termsVersion) {}

  private final TermsCatalogService termsCatalogService;
  private final ConsentGuestNoticeAckRepository ackRepository;

  public GuestLinkConsentService(
      TermsCatalogService termsCatalogService, ConsentGuestNoticeAckRepository ackRepository) {
    this.termsCatalogService = termsCatalogService;
    this.ackRepository = ackRepository;
  }

  public Verified verify(Purpose purpose, GuestLinkConsentInput.Claim claim) {
    TermsVersionView terms =
        termsCatalogService
            .findInForceByCode(purpose.code())
            .orElseThrow(() -> new IllegalStateException("시행 중인 링크 개인정보 수집·이용 동의 항목이 없습니다."));
    if (!GuestLinkConsentCatalog.VERSION.equals(terms.version())) {
      throw new IllegalStateException("시행 중인 동의 항목 버전이 코드의 동의 문구 버전과 다릅니다.");
    }
    if (!terms.version().equals(claim.copyVersion())) {
      throw new BusinessException(ErrorCode.CONSENT_VERSION_CHANGED);
    }
    return new Verified(purpose.code(), terms.version());
  }

  public void recordCustomerLink(
      Verified consent,
      Long officeId,
      Long linkId,
      String actionType,
      Integer resourceVersion,
      Instant at) {
    ackRepository.save(
        ConsentGuestNoticeAck.customerLink(
            officeId,
            linkId,
            consent.termsCode(),
            consent.termsVersion(),
            actionType,
            resourceVersion,
            at));
  }

  public void recordApproverLink(
      Verified consent,
      Long officeId,
      Long linkId,
      String actionType,
      Integer resourceVersion,
      Instant at) {
    ackRepository.save(
        ConsentGuestNoticeAck.approverLink(
            officeId,
            linkId,
            consent.termsCode(),
            consent.termsVersion(),
            actionType,
            resourceVersion,
            at));
  }

  public void recordApproverProfile(
      Verified consent,
      Long officeId,
      Long profileId,
      String actionType,
      Integer resourceVersion,
      Instant at) {
    ackRepository.save(
        ConsentGuestNoticeAck.portal(
            officeId,
            profileId,
            consent.termsCode(),
            consent.termsVersion(),
            actionType,
            resourceVersion,
            at));
  }
}
