package com.sairo.be.domain.legal.seed;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.legal.entity.TermsCategory;
import com.sairo.be.domain.legal.repository.TermsCatalogRepository;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;

@IntegrationTest
class TermsCatalogPrivacy113MigrationTest extends AuthIntegrationTestBase {
  private static final String READ_HASH =
      "SELECT content_hash FROM terms_catalog WHERE terms_code = 'PRIVACY' AND terms_version = ?";

  @Autowired private TermsCatalogRepository repository;

  @Test
  void 실제_카탈로그_적용부터_신규_고지가_표시되고_이전_고지는_보존된다() throws Exception {
    runMigration("V79__add_terms_catalog_privacy_1_1_2.sql");
    String previousHash = jdbcTemplate.queryForObject(READ_HASH, String.class, "1.1.2");
    OffsetDateTime before = databaseTime();
    runMigration("V93__add_terms_catalog_privacy_1_1_3.sql");
    OffsetDateTime after = databaseTime();
    OffsetDateTime effective =
        jdbcTemplate.queryForObject(
            "SELECT effective_at FROM terms_catalog WHERE terms_code = 'PRIVACY' AND terms_version"
                + " = '1.1.3'",
            OffsetDateTime.class);

    runMigration("V93__add_terms_catalog_privacy_1_1_3.sql");
    assertThat(effective).isBetween(before, after);
    assertThat(jdbcTemplate.queryForObject(READ_HASH, String.class, "1.1.2"))
        .isEqualTo(previousHash);
    assertThat(jdbcTemplate.queryForObject(READ_HASH, String.class, "1.1.3"))
        .isEqualTo("a8eb291d187a2edfd11110aa650c558bc89f79ee15ab0d899b8de2dd74bc3175");
    assertThat(serviceAt(effective.toInstant().minusMillis(1)).findInForceByCode("PRIVACY"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.1.2");
    assertThat(serviceAt(effective.toInstant()).findInForceByCode("PRIVACY"))
        .hasValueSatisfying(
            notice -> {
              assertThat(notice.version()).isEqualTo("1.1.3");
              assertThat(notice.category()).isEqualTo(TermsCategory.NOTICE);
              assertThat(notice.required()).isFalse();
              assertThat(notice.reconsentRequired()).isFalse();
              assertThat(notice.isAgreeable()).isFalse();
            });
  }

  private void runMigration(String file) throws Exception {
    jdbcTemplate.execute(
        new ClassPathResource("db/migration/" + file).getContentAsString(StandardCharsets.UTF_8));
  }

  private OffsetDateTime databaseTime() {
    return jdbcTemplate.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class);
  }

  private TermsCatalogService serviceAt(Instant now) {
    return new TermsCatalogService(repository, Clock.fixed(now, ZoneOffset.UTC), false);
  }
}
