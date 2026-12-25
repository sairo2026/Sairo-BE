package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.legal.dto.response.GuestLinkConsentResponse;
import com.sairo.be.domain.legal.service.GuestLinkConsentCatalog;
import com.sairo.be.domain.legal.service.GuestLinkConsentViewFactory;
import com.sairo.be.domain.legal.service.RetentionRuleLookup;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class CustomerLinkNoticeProvider {

  public static final String NOTICE_CODE = "GUEST_LINK_NOTICE_CUSTOMER";

  public record Notice(String noticeCode, String noticeVersion, int retentionDays) {}

  private final TermsCatalogService termsCatalogService;
  private final RetentionRuleLookup retentionRules;
  private final GuestLinkConsentViewFactory consentViews;

  public CustomerLinkNoticeProvider(
      TermsCatalogService termsCatalogService,
      RetentionRuleLookup retentionRules,
      GuestLinkConsentViewFactory consentViews) {
    this.termsCatalogService = termsCatalogService;
    this.retentionRules = retentionRules;
    this.consentViews = consentViews;
  }

  public GuestLinkConsentResponse consent(
      Notice notice, String officeName, String officeContactPhone) {
    return consentViews.view(
        GuestLinkConsentCatalog.Purpose.CUSTOMER,
        notice.retentionDays(),
        officeName,
        officeContactPhone);
  }

  public Notice current() {
    TermsVersionView terms =
        termsCatalogService
            .findInForceByCode(NOTICE_CODE)
            .orElseThrow(() -> new IllegalStateException("시행 중인 고객 링크 개인정보 안내가 없습니다."));
    int retentionDays =
        retentionRules
            .retentionDays(VisitCustomerLinkService.RETENTION_RULE)
            .orElseThrow(() -> new IllegalStateException("비회원 링크 입력 데이터 보관 규칙이 없습니다."));
    return new Notice(NOTICE_CODE, terms.version(), retentionDays);
  }
}
