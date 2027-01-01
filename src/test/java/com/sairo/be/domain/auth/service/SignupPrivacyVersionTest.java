package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.TermsAgreementRepository;
import com.sairo.be.domain.legal.entity.TermsCategory;
import com.sairo.be.domain.legal.entity.TermsDisplayContext;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SignupPrivacyVersionTest {

  private final TermsCatalogService catalog = mock(TermsCatalogService.class);
  private final TermsAgreementService service =
      new TermsAgreementService(
          catalog,
          mock(TermsAgreementRepository.class),
          mock(AppUserRepository.class),
          mock(MarketingConsentService.class),
          Clock.systemUTC());

  @Test
  void 약관을_확인한_뒤_새_처리방침이_시행돼도_확인할_때의_판을_남긴다() {
    when(catalog.findInForce(TermsDisplayContext.SIGNUP)).thenReturn(List.of(privacy("1.0")));
    when(catalog.findInForceByCode("PRIVACY")).thenReturn(Optional.of(privacy("1.1")));

    assertThat(service.validateSignupAgreements(List.of(), true).privacyVersion()).isEqualTo("1.0");
  }

  @Test
  void 가입_목록에_처리방침이_없으면_시행_중인_판을_남긴다() {
    when(catalog.findInForce(TermsDisplayContext.SIGNUP)).thenReturn(List.of());
    when(catalog.findInForceByCode("PRIVACY")).thenReturn(Optional.of(privacy("1.1")));

    assertThat(service.validateSignupAgreements(List.of(), true).privacyVersion()).isEqualTo("1.1");
  }

  private static TermsVersionView privacy(String version) {
    return new TermsVersionView(
        "PRIVACY",
        version,
        "개인정보처리방침",
        TermsCategory.NOTICE,
        false,
        "/legal/privacy",
        Instant.EPOCH,
        false,
        null);
  }
}
