package com.sairo.be.domain.legal.seed;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.legal.entity.TermsDisplayContext;
import com.sairo.be.domain.legal.repository.TermsCatalogRepository;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;

@IntegrationTest
class TermsCatalogTos12MigrationTest extends AuthIntegrationTestBase {
  private static final Instant EFFECTIVE = Instant.parse("2026-12-13T10:00:00Z");

  @Autowired private TermsCatalogRepository repository;

  @Test
  void 기존_이용약관_동의는_유효하고_신규_가입_문서만_시행_시각에_전환된다() throws Exception {
    jdbcTemplate.update("DELETE FROM terms_catalog WHERE terms_code = 'TOS'");
    jdbcTemplate.update(
        """
        INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url,
            content_hash, effective_at, display_context, reconsent_required)
        VALUES ('TOS', '1.1', '사이로 이용약관', 'TERMS', true, '/legal/terms',
            '2a9fae7a75eef01efdce8b33cc7a195fa74c92bc762c683472152ff480c5ef94',
            TIMESTAMPTZ '2026-12-01 00:00:00+09', 'SIGNUP', false)
        """);
    String migration =
        new ClassPathResource("db/migration/V94__schedule_tos_1_2.sql")
            .getContentAsString(StandardCharsets.UTF_8);
    jdbcTemplate.execute(migration);
    jdbcTemplate.execute(migration);

    TermsCatalogService before =
        new TermsCatalogService(
            repository, Clock.fixed(EFFECTIVE.minusMillis(1), ZoneOffset.UTC), true);
    TermsCatalogService after =
        new TermsCatalogService(repository, Clock.fixed(EFFECTIVE, ZoneOffset.UTC), true);
    TermsCatalogService held =
        new TermsCatalogService(repository, Clock.fixed(EFFECTIVE, ZoneOffset.UTC), false);
    assertThat(before.findInForceByCode("TOS"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.1");
    assertThat(after.findInForceByCode("TOS"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.2");
    assertThat(after.isAgreementCurrent("TOS", "1.1")).isTrue();
    assertThat(held.findInForceByCode("TOS"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.1");
    assertThat(held.findInForce(TermsDisplayContext.SIGNUP))
        .filteredOn(view -> "TOS".equals(view.termsCode()))
        .extracting(TermsVersionView::version)
        .containsExactly("1.1");
    assertThat(held.isAgreementCurrent("TOS", "1.1")).isTrue();
    assertThat(held.findVersion("TOS", "1.2")).isPresent();
    assertThat(after.findReconsentCandidates())
        .extracting(TermsVersionView::termsCode)
        .doesNotContain("TOS");
  }
}
