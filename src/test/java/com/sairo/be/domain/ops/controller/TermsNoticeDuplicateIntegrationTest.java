package com.sairo.be.domain.ops.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.ops.repository.OpsContentRepository;
import com.sairo.be.domain.ops.repository.OpsContentRepository.PolicyRow;
import com.sairo.be.domain.ops.service.TermsChangeNoticeService;
import com.sairo.be.domain.ops.service.TermsEffectiveNoticeService;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TermsFixtures;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class TermsNoticeDuplicateIntegrationTest extends OpsIntegrationTestBase {

  private static final Instant EFFECTIVE = Instant.parse("2027-01-04T15:00:00Z");
  private static final Instant NOW = EFFECTIVE.minus(Duration.ofDays(10));

  @Autowired private TermsEffectiveNoticeService effectiveNotice;
  @Autowired private TermsChangeNoticeService changeNotice;
  @Autowired private OpsContentRepository contentRepository;

  private long operatorId;

  @BeforeEach
  void setUpTerms() {
    appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    operatorId =
        createOperator("terms-dup-" + System.nanoTime(), "운영자", OperatorRole.SECURITY_ADMIN).id();
    TermsFixtures.insert(
        jdbcTemplate,
        "TOS",
        "2027-01-05",
        "이용약관",
        "TERMS",
        true,
        EFFECTIVE.toString(),
        false,
        "문구를 고쳤습니다.");
  }

  private PolicyRow publishPolicy(String docType, Instant effectiveAt) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
                + " requires_consent, effective_at, published_at, created_by_operator_id,"
                + " reviewed_by_operator_id, published_by_operator_id) VALUES (?, '2027-01-05',"
                + " 'PUBLISHED', '본문', '문구를 고쳤습니다.', false, ?, now(), ?, ?, ?) RETURNING id",
            Long.class,
            docType,
            Timestamp.from(effectiveAt),
            operatorId,
            operatorId,
            operatorId);
    return new PolicyRow(
        id,
        docType,
        "2027-01-05",
        "PUBLISHED",
        "본문",
        "문구를 고쳤습니다.",
        null,
        false,
        effectiveAt,
        NOW,
        operatorId,
        operatorId,
        operatorId);
  }

  private long termsNotices() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification WHERE notification_type = 'TERMS_CHANGED'", Long.class);
  }

  @Test
  void 시행_전_안내를_먼저_보냈으면_같은_시행일의_게시_안내를_다시_보내지_않는다() {
    effectiveNotice.sendDue(NOW);
    assertThat(termsNotices()).isEqualTo(1);

    changeNotice.sendOnce(publishPolicy("TERMS", EFFECTIVE), NOW);

    assertThat(termsNotices()).isEqualTo(1);
    assertThat(contentRepository.termsEffectiveNoticeSent("TERMS", EFFECTIVE)).isTrue();
  }

  @Test
  void 게시_안내를_먼저_보냈으면_같은_시행일의_시행_전_안내를_다시_보내지_않는다() {
    changeNotice.sendOnce(publishPolicy("TERMS", EFFECTIVE), NOW);
    assertThat(termsNotices()).isEqualTo(1);

    effectiveNotice.sendDue(NOW);

    assertThat(termsNotices()).isEqualTo(1);
    assertThat(contentRepository.termsChangeNoticeSent("TOS", EFFECTIVE)).isTrue();
  }

  @Test
  void 시행일이_다르거나_문서_종류가_다르면_별개의_사건으로_각각_보낸다() {
    changeNotice.sendOnce(publishPolicy("PRIVACY", EFFECTIVE), NOW);
    assertThat(termsNotices()).isEqualTo(1);

    effectiveNotice.sendDue(NOW);

    assertThat(termsNotices()).isEqualTo(2);
  }

  @Test
  void 시행일이_다른_게시_안내는_시행_전_안내를_막지_않는다() {
    changeNotice.sendOnce(publishPolicy("TERMS", EFFECTIVE.plus(Duration.ofDays(30))), NOW);
    assertThat(termsNotices()).isEqualTo(1);

    effectiveNotice.sendDue(NOW);

    assertThat(termsNotices()).isEqualTo(2);
  }
}
