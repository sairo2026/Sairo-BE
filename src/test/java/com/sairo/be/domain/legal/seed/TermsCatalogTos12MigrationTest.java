package com.sairo.be.domain.legal.seed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.sairo.be.domain.billing.service.SystemJobFailure;
import com.sairo.be.domain.home.service.NotificationPublisherService;
import com.sairo.be.domain.legal.entity.TermsDisplayContext;
import com.sairo.be.domain.legal.repository.TermsCatalogRepository;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.legal.service.TermsVersionView;
import com.sairo.be.domain.ops.service.TermsEffectiveNoticeService;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class TermsCatalogTos12MigrationTest extends AuthIntegrationTestBase {
  private static final Instant EFFECTIVE = Instant.parse("2026-12-15T10:00:00Z");
  private static final String NOTICE_SUMMARY = "회사의 개인정보 처리 위탁에 관한 책임과 별도 재위탁 동의 절차를 명확히 했습니다.";

  @Autowired private TermsCatalogRepository repository;
  @Autowired private TermsEffectiveNoticeService advanceNotices;
  @MockitoSpyBean private NotificationPublisherService publisher;

  @Test
  void 두_번째_알림에서_실패해도_다음_주기에_수신자별로_한_번만_알린다() throws Exception {
    jdbcTemplate.execute(
        new ClassPathResource("legal/tos-1-2-scheduled-fixture.sql")
            .getContentAsString(StandardCharsets.UTF_8));
    long first = saveEmailUser("terms-test-first@example.test", "010-1000-1001").getId();
    long second = saveEmailUser("terms-test-second@example.test", "010-1000-1002").getId();
    var calls = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (calls.incrementAndGet() == 2) {
                throw new IllegalStateException("합성 두 번째 알림 오류");
              }
              return invocation.callRealMethod();
            })
        .when(publisher)
        .publish(any());
    Instant start = EFFECTIVE.minus(Duration.ofMinutes(40));
    assertThatThrownBy(() -> advanceNotices.sendTos12Due(start))
        .isInstanceOf(SystemJobFailure.class);
    String notices =
        "SELECT count(*) FROM notification WHERE notification_type='TERMS_CHANGED'"
            + " AND recipient_user_id IN (?, ?)";
    assertThat(jdbcTemplate.queryForObject(notices, Integer.class, first, second)).isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM system_job_run WHERE idempotency_key ="
                    + " 'terms-effective-notice:TOS:1.2'",
                Integer.class))
        .isZero();
    advanceNotices.sendTos12Due(start.plus(Duration.ofMinutes(5)));
    advanceNotices.sendTos12Due(start.plus(Duration.ofMinutes(10)));
    assertThat(jdbcTemplate.queryForObject(notices, Integer.class, first, second)).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForList(
                """
                SELECT n.message, d.email_body FROM notification n
                JOIN notification_delivery d ON d.notification_id = n.id AND d.channel = 'EMAIL'
                WHERE n.notification_type = 'TERMS_CHANGED' AND n.recipient_user_id IN (?, ?)
                """,
                first,
                second))
        .hasSize(2)
        .allSatisfy(
            row -> {
              assertThat((String) row.get("message")).contains(NOTICE_SUMMARY, "19:00(KST)");
              assertThat((String) row.get("email_body")).contains(NOTICE_SUMMARY, "19:00(KST)");
            });
  }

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
        new ClassPathResource("legal/tos-1-2-scheduled-fixture.sql")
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
        .isEqualTo("1.1");
    assertThat(after.isAgreementCurrent("TOS", "1.2")).isFalse();
    jdbcTemplate.update(
        """
        INSERT INTO system_job_run
          (job_name, idempotency_key, status, started_at, finished_at, error_code)
        VALUES ('terms-effective-notice', 'terms-effective-notice:TOS:1.2', 'SUCCESS',
                  TIMESTAMPTZ '2026-12-15 18:20:00+09', TIMESTAMPTZ '2026-12-15 18:20:02+09', NULL),
               ('terms-notice-event', 'terms-notice-event:TERMS:1.2:2026-12-15', 'SUCCESS',
                  TIMESTAMPTZ '2026-12-15 18:20:00+09', TIMESTAMPTZ '2026-12-15 18:20:01+09',
                  'SKIPPED')
        """);
    assertThat(after.findInForceByCode("TOS"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.1");
    jdbcTemplate.update(
        """
        UPDATE system_job_run SET error_code = NULL, finished_at = TIMESTAMPTZ '2026-12-15 19:00:00+09'
        WHERE idempotency_key = 'terms-notice-event:TERMS:1.2:2026-12-15'
        """);
    assertThat(after.findInForceByCode("TOS"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.1");
    jdbcTemplate.update(
        """
        UPDATE system_job_run SET finished_at = TIMESTAMPTZ '2026-12-15 18:20:01+09'
        WHERE idempotency_key = 'terms-notice-event:TERMS:1.2:2026-12-15'
        """);
    assertThat(after.findInForceByCode("TOS"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.2");
    assertThat(after.isAgreementCurrent("TOS", "1.1")).isTrue();
    assertThat(after.isAgreementCurrent("TOS", "1.2")).isTrue();
    assertThat(held.findInForceByCode("TOS"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.1");
    assertThat(held.findInForce(TermsDisplayContext.SIGNUP))
        .filteredOn(view -> "TOS".equals(view.termsCode()))
        .extracting(TermsVersionView::version)
        .containsExactly("1.1");
    jdbcTemplate.update(
        """
        INSERT INTO terms_catalog (terms_code, terms_version, title, category, required, document_url,
            content_hash, effective_at, display_context, reconsent_required)
        VALUES ('TOS', '1.1.1', '사이로 이용약관', 'TERMS', true, '/legal/terms', repeat('a', 64),
            TIMESTAMPTZ '2026-12-10 00:00:00+09', 'SIGNUP', false)
        """);
    assertThat(held.findInForceByCode("TOS"))
        .get()
        .extracting(TermsVersionView::version)
        .isEqualTo("1.1.1");
    jdbcTemplate.update("DELETE FROM terms_catalog WHERE terms_version = '1.1.1'");
    assertThat(held.isAgreementCurrent("TOS", "1.1")).isTrue();
    assertThat(held.isAgreementCurrent("TOS", "1.2")).isFalse();
    assertThat(held.findVersion("TOS", "1.2"))
        .get()
        .satisfies(view -> assertThat(view.changeSummary()).startsWith(NOTICE_SUMMARY));
    assertThat(after.findReconsentCandidates())
        .extracting(TermsVersionView::termsCode)
        .doesNotContain("TOS");
  }
}
