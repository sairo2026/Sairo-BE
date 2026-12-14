package com.sairo.be.domain.legal.seed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.entity.TermsDisplayContext;
import com.sairo.be.domain.legal.repository.TermsCatalogRepository;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.domain.ops.repository.OpsContentRepository;
import com.sairo.be.domain.ops.repository.OpsContentRepository.UpcomingTerms;
import com.sairo.be.domain.ops.repository.OpsLegalOpsRepository;
import com.sairo.be.domain.ops.repository.OpsLegalOpsRepository.TermsRow;
import com.sairo.be.domain.ops.service.TermsContentHash;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.LegalCatalogFixtures;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;

@SuppressWarnings({"rawtypes", "unchecked"})
@IntegrationTest
class TermsCatalogPrivacy112MigrationTest extends AuthIntegrationTestBase {

  private static final String SEED =
      "db/migration/V15__seed_terms_catalog_and_legal_retention_rules.sql";
  private static final String PRIVACY_1_1_1 =
      "db/migration/V74__add_terms_catalog_privacy_1_1_1.sql";
  private static final String PRIVACY_1_1_2 =
      "db/migration/V79__add_terms_catalog_privacy_1_1_2.sql";

  private static final String FRONTEND_HASH =
      "d487034ab5325a256672c7f1f54c47eae20c3b59f47f904e25d1940bc283535b";
  private static final String PRIVACY_1_1_1_HASH =
      "3422afb570e7775a61ef15977d444163e5c8ced1da773519f5e292dc4063c162";
  private static final String PRIVACY_1_1_HASH =
      "371004f23c65f23e841feb1e20ca89251ad32b226e2bae7decf12aa2e6461cd4";
  private static final String ROW_QUERY =
      "SELECT terms_code, terms_version, title, category, required, document_url,"
          + " content_hash, effective_at, display_context, reconsent_required, change_summary,"
          + " last_hash_checked_at, last_hash_check_result FROM terms_catalog"
          + " WHERE terms_code = 'PRIVACY' AND terms_version = ?";

  private static final Instant V1_1_EFFECTIVE = Instant.parse("2026-11-30T15:00:00Z");
  private static final Instant V1_1_1_EFFECTIVE = Instant.parse("2026-12-11T15:00:00Z");
  private static final Instant V1_1_2_EFFECTIVE = Instant.parse("2026-12-12T07:28:20.479Z");

  @Autowired private TermsCatalogRepository termsCatalogRepository;
  @Autowired private OpsLegalOpsRepository opsLegalOpsRepository;
  @Autowired private OpsContentRepository opsContentRepository;

  @BeforeEach
  void 시드와_시행_중인_1_1_1_행을_만든다() throws Exception {
    jdbcTemplate.execute("DELETE FROM terms_catalog");
    run(SEED);
    jdbcTemplate.update(
        "INSERT INTO terms_catalog (terms_code, terms_version, title, category, required,"
            + " document_url, content_hash, effective_at, display_context, reconsent_required,"
            + " change_summary) VALUES ('PRIVACY', '1.1', '사이로 개인정보처리방침', 'NOTICE', false,"
            + " '/legal/privacy', ?, ?, 'SIGNUP', false, '1.1 변경 요약입니다.')",
        PRIVACY_1_1_HASH,
        java.sql.Timestamp.from(V1_1_EFFECTIVE));
    run(PRIVACY_1_1_1);
  }

  private void run(String path) throws Exception {
    jdbcTemplate.execute(new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8));
  }

  private Map<String, Object> row(String version) {
    return jdbcTemplate.queryForMap(ROW_QUERY, version);
  }

  private TermsCatalogService serviceAt(Instant now) {
    return new TermsCatalogService(termsCatalogRepository, Clock.fixed(now, ZoneOffset.UTC), false);
  }

  private static String versionOf(List<TermsVersionView> views, String code) {
    return views.stream()
        .filter(view -> view.termsCode().equals(code))
        .map(TermsVersionView::version)
        .findFirst()
        .orElseThrow();
  }

  @Test
  void 새_행은_프런트엔드_원문_해시와_고지_분류로_들어가고_이전_행은_그대로다() throws Exception {
    Map<String, Object> before11 = row("1.1");
    Map<String, Object> before111 = row("1.1.1");

    run(PRIVACY_1_1_2);

    assertThat(row("1.1")).isEqualTo(before11);
    assertThat(row("1.1.1")).isEqualTo(before111);
    Map<String, Object> added = row("1.1.2");
    assertThat(added)
        .containsEntry("title", "사이로 개인정보처리방침")
        .containsEntry("category", "NOTICE")
        .containsEntry("required", false)
        .containsEntry("document_url", "/legal/privacy")
        .containsEntry("display_context", "SIGNUP")
        .containsEntry("reconsent_required", false)
        .containsEntry("last_hash_checked_at", null)
        .containsEntry("last_hash_check_result", null);
    assertThat(((String) added.get("content_hash")).trim()).isEqualTo(FRONTEND_HASH);
    assertThat(((java.sql.Timestamp) added.get("effective_at")).toInstant())
        .isEqualTo(V1_1_2_EFFECTIVE);
    assertThat((String) added.get("change_summary"))
        .isEqualTo(
            "개인정보처리방침 1.1.2는 정정본입니다. 이메일 발송 업체를 서울 리전의 서비스로 바꾼 사실에 맞춰"
                + " 바로잡았습니다. 이미 이루어진 처리는 이 정정으로 소급해 달라지지 않습니다.");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT terms_version FROM terms_catalog WHERE terms_code = 'PRIVACY'"
                    + " ORDER BY terms_version",
                String.class))
        .containsExactly("1.0", "1.1", "1.1.1", "1.1.2");
  }

  @Test
  void 시행_시각은_1_1_1보다_늦어_현재_버전_조회가_한_행만_고른다() throws Exception {
    run(PRIVACY_1_1_2);

    assertThat(V1_1_2_EFFECTIVE).isAfter(V1_1_1_EFFECTIVE);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(DISTINCT effective_at) FROM terms_catalog"
                    + " WHERE terms_code = 'PRIVACY'",
                Integer.class))
        .isEqualTo(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM terms_catalog WHERE terms_code = 'PRIVACY'", Integer.class));
  }

  @Test
  void 프런트엔드_원문_사본의_해시가_등록한_해시와_같다() {
    assertThat(TermsContentHash.of(LegalCatalogFixtures.source("PRIVACY", "1.1.2")))
        .isEqualTo(FRONTEND_HASH);
    assertThat(TermsContentHash.of(LegalCatalogFixtures.source("PRIVACY", "1.1.1")))
        .isEqualTo(PRIVACY_1_1_1_HASH);
    assertThat(TermsContentHash.of(LegalCatalogFixtures.source("PRIVACY", "1.1")))
        .isEqualTo(PRIVACY_1_1_HASH);
    assertThat(LegalCatalogFixtures.migratedCatalog())
        .anySatisfy(
            row -> {
              assertThat(row.termsCode()).isEqualTo("PRIVACY");
              assertThat(row.version()).isEqualTo("1.1.2");
              assertThat(row.contentHash()).isEqualTo(FRONTEND_HASH);
            });
  }

  @Test
  void 두_번_적용해도_행이_하나이고_값이_같다() throws Exception {
    run(PRIVACY_1_1_2);
    Map<String, Object> once = row("1.1.2");

    run(PRIVACY_1_1_2);

    assertThat(row("1.1.2")).isEqualTo(once);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM terms_catalog WHERE terms_code = 'PRIVACY'", Integer.class))
        .isEqualTo(4);
  }

  @Test
  void 현재_버전은_시행_시각으로_정해져_1_1_2_시행_뒤에는_1_1_1이_다시_내려오지_않는다() throws Exception {
    run(PRIVACY_1_1_2);

    assertThat(
            versionOf(
                serviceAt(V1_1_2_EFFECTIVE.minusSeconds(1)).findInForce(TermsDisplayContext.SIGNUP),
                "PRIVACY"))
        .isEqualTo("1.1.1");
    for (Instant now :
        List.of(
            V1_1_2_EFFECTIVE,
            Instant.parse("2026-12-12T12:00:00Z"),
            Instant.parse("2026-12-16T15:00:00Z"),
            Instant.parse("2027-06-01T00:00:00Z"))) {
      TermsCatalogService service = serviceAt(now);
      assertThat(versionOf(service.findInForce(TermsDisplayContext.SIGNUP), "PRIVACY"))
          .as(now.toString())
          .isEqualTo("1.1.2");
      assertThat(service.findInForceByCode("PRIVACY"))
          .as(now.toString())
          .get()
          .extracting(TermsVersionView::version)
          .isEqualTo("1.1.2");
    }
  }

  @Test
  void 정정본은_재동의를_요구하지_않아_이전_버전에_받은_기록이_계속_유효하다() throws Exception {
    run(PRIVACY_1_1_2);
    TermsCatalogService afterEffective = serviceAt(Instant.parse("2026-12-20T00:00:00Z"));

    assertThat(afterEffective.isAgreementCurrent("PRIVACY", "1.1")).isTrue();
    assertThat(afterEffective.isAgreementCurrent("PRIVACY", "1.1.1")).isTrue();
    assertThat(afterEffective.isAgreementCurrent("PRIVACY", "1.1.2")).isTrue();
    assertThat(afterEffective.findReconsentCandidates())
        .extracting(TermsVersionView::termsCode)
        .doesNotContain("PRIVACY");
  }

  @Test
  void 해시_점검은_시행일_뒤에_1_1_2만_대조하고_시행일_전에는_1_1_1과_함께_본다() throws Exception {
    run(PRIVACY_1_1_2);

    List<String> after = new ArrayList<>();
    for (TermsRow row : opsLegalOpsRepository.liveTerms(Instant.parse("2026-12-16T15:00:00Z"))) {
      if (row.termsCode().equals("PRIVACY")) {
        after.add(row.version() + ":" + row.contentHash().trim());
      }
    }
    assertThat(after).containsExactly("1.1.2:" + FRONTEND_HASH);

    List<String> before = new ArrayList<>();
    for (TermsRow row : opsLegalOpsRepository.liveTerms(V1_1_2_EFFECTIVE.minusSeconds(30))) {
      if (row.termsCode().equals("PRIVACY")) {
        before.add(row.version());
      }
    }
    assertThat(before).containsExactly("1.1.1", "1.1.2");
  }

  @Test
  void 시행일이_지난_행은_14일_전_안내_대상이_아니다() throws Exception {
    run(PRIVACY_1_1_2);

    List<UpcomingTerms> afterEffective =
        opsContentRepository.upcomingTerms(
            V1_1_2_EFFECTIVE, V1_1_2_EFFECTIVE.plusSeconds(14L * 24 * 3600));
    assertThat(afterEffective).extracting(UpcomingTerms::termsCode).doesNotContain("PRIVACY");

    List<UpcomingTerms> beforeEffective =
        opsContentRepository.upcomingTerms(
            V1_1_2_EFFECTIVE.minusSeconds(30), V1_1_2_EFFECTIVE.plusSeconds(30));
    assertThat(beforeEffective)
        .filteredOn(terms -> terms.termsCode().equals("PRIVACY"))
        .singleElement()
        .satisfies(
            terms -> {
              assertThat(terms.termsVersion()).isEqualTo("1.1.2");
              assertThat(terms.reconsentRequired()).isFalse();
            });
  }

  @Test
  void 약관_목록_응답은_1_1_2를_내린다() throws Exception {
    run(PRIVACY_1_1_2);

    mockMvc
        .perform(get("/api/terms"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[?(@.termsCode=='PRIVACY')].version").value("1.1.2"))
        .andExpect(jsonPath("$.items[?(@.termsCode=='PRIVACY')].required").value(false))
        .andExpect(jsonPath("$.items[?(@.termsCode=='PRIVACY')].category").value("NOTICE"))
        .andExpect(jsonPath("$.items[?(@.termsCode=='PRIVACY')].reconsentRequired").value(false));
  }
}
