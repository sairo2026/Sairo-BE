package com.sairo.be.domain.legal.seed;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.auth.service.ReconsentService;
import com.sairo.be.domain.auth.service.TermsAgreementService;
import com.sairo.be.domain.legal.entity.TermsCategory;
import com.sairo.be.domain.legal.repository.TermsCatalogRepository;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.repository.OpsContentRepository;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

@IntegrationTest
class TermsCatalogPrivacy121MigrationTest extends OpsConsoleTestBase {

  private static final Instant EFFECTIVE = Instant.parse("2026-12-21T15:00:00Z");
  private static final Instant V113_PUBLISHED = Instant.parse("2026-12-14T03:00:00Z");
  private static final String OTHERS =
      "SELECT * FROM terms_catalog WHERE NOT (terms_code = 'PRIVACY' AND terms_version = '1.2.1')"
          + " ORDER BY terms_code, terms_version";

  @Autowired private TermsCatalogRepository catalog;
  @Autowired private TermsAgreementService agreements;
  @Autowired private ReconsentService reconsent;
  @Autowired private OpsContentRepository content;

  @BeforeEach
  void setUp() throws Exception {
    jdbcTemplate.execute("DELETE FROM terms_catalog");
    run("__seed_terms_catalog_and_legal_retention_rules.sql");
    run("__add_terms_catalog_privacy_1_1_1.sql");
    run("__add_terms_catalog_privacy_1_1_2.sql");
    run("__add_terms_catalog_privacy_1_1_3.sql");
  }

  private void run(String file) throws Exception {
    Resource[] found =
        new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*" + file);
    assertThat(found).hasSize(1);
    jdbcTemplate.execute(found[0].getContentAsString(StandardCharsets.UTF_8));
  }

  private void migrate() throws Exception {
    run("__add_terms_catalog_privacy_1_2_1.sql");
  }

  private void publishedAt(Instant at) {
    jdbcTemplate.update(
        "UPDATE terms_catalog SET effective_at = ? WHERE terms_code = 'PRIVACY' AND terms_version"
            + " = '1.1.3'",
        Timestamp.from(at));
  }

  private String privacyVersionAt(Instant now) {
    return new TermsCatalogService(catalog, Clock.fixed(now, ZoneOffset.UTC), false)
        .findInForceByCode("PRIVACY")
        .map(TermsVersionView::version)
        .orElseThrow();
  }

  @Test
  void 게시된_1_2_1_고지를_시행_시각부터_보이고_이전_행은_바꾸지_않는다() throws Exception {
    publishedAt(V113_PUBLISHED);
    List<Map<String, Object>> before = jdbcTemplate.queryForList(OTHERS);

    migrate();
    migrate();

    assertThat(jdbcTemplate.queryForList(OTHERS)).isEqualTo(before);
    assertThat(privacyVersionAt(EFFECTIVE.minusMillis(1))).isEqualTo("1.1.3");
    assertThat(privacyVersionAt(EFFECTIVE)).isEqualTo("1.2.1");
    assertThat(agreements.publishedPrivacyVersion()).isEqualTo("1.2.1");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT content_hash FROM terms_catalog WHERE terms_code = 'PRIVACY' AND"
                    + " terms_version = '1.2.1'",
                String.class))
        .isEqualTo("65825cb1441c3d7ace8b24316f40956ef187696da14b5f2196d2ae1b71e4ba6b");
  }

  @Test
  void 새로_만든_데이터베이스에서도_1_1_3보다_나중_고지로_보인다() throws Exception {
    publishedAt(Instant.now());

    migrate();

    assertThat(agreements.publishedPrivacyVersion()).isEqualTo("1.2.1");
    assertThat(privacyVersionAt(EFFECTIVE.minusMillis(1))).isEqualTo("1.1.3");
  }

  @Test
  void 기존_회원은_재동의나_안내_메일_없이_받은_동의를_그대로_쓴다() throws Exception {
    publishedAt(V113_PUBLISHED);
    long userId = staff(OfficeMembershipRole.OWNER).user().getId();
    jdbcTemplate.update(
        "INSERT INTO terms_agreement (user_id, terms_code, terms_version, agreed, consent_path,"
            + " recorded_at) VALUES (?, 'TOS', '1.0', true, 'SIGNUP_EMAIL', now())",
        userId);
    TermsCatalogService terms = new TermsCatalogService(catalog, Clock.systemUTC(), false);
    boolean currentBefore = terms.isAgreementCurrent("TOS", "1.0");
    var pendingBefore = reconsent.findPending(userId);
    var agreementsBefore = jdbcTemplate.queryForList("SELECT * FROM terms_agreement ORDER BY id");

    migrate();

    assertThat(reconsent.findPending(userId)).isEqualTo(pendingBefore);
    assertThat(terms.findReconsentCandidates())
        .extracting(TermsVersionView::termsCode)
        .doesNotContain("PRIVACY");
    assertThat(terms.isAgreementCurrent("TOS", "1.0")).isEqualTo(currentBefore).isTrue();
    assertThat(jdbcTemplate.queryForList("SELECT * FROM terms_agreement ORDER BY id"))
        .isEqualTo(agreementsBefore);
    Instant now = Instant.now();
    assertThat(content.upcomingTerms(now, now.plus(Duration.ofDays(60)))).isEmpty();
    assertThat(terms.findInForceByCode("PRIVACY"))
        .hasValueSatisfying(
            notice -> {
              assertThat(notice.category()).isEqualTo(TermsCategory.NOTICE);
              assertThat(notice.required()).isFalse();
              assertThat(notice.reconsentRequired()).isFalse();
              assertThat(notice.isAgreeable()).isFalse();
            });
  }
}
