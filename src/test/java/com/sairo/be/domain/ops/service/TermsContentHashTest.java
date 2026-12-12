package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.ops.dto.response.OpsLegalOpsResponses.TermsHashCheckRunResponse;
import com.sairo.be.support.fixture.LegalCatalogFixtures;
import com.sairo.be.support.fixture.LegalSourceFixtures;
import java.util.List;
import org.junit.jupiter.api.Test;

class TermsContentHashTest {

  @Test
  void 프런트엔드_본문_상수의_해시는_약관_카탈로그에_등록된_값과_같다() {
    assertThat(TermsContentHash.of(LegalSourceFixtures.MARKETING_1_0))
        .isEqualTo(LegalSourceFixtures.MARKETING_1_0_HASH);
  }

  @Test
  void 마이그레이션이_만든_카탈로그의_모든_행은_게시_원문의_해시와_같다() {
    List<LegalCatalogFixtures.CatalogRow> rows = LegalCatalogFixtures.migratedCatalog();

    assertThat(rows)
        .extracting(row -> row.termsCode() + ":" + row.version())
        .containsExactlyInAnyOrder(
            "TOS:1.0",
            "TOS:1.1",
            "PRIVACY:1.0",
            "PRIVACY:1.1",
            "PRIVACY:1.1.1",
            "PRIVACY:1.1.2",
            "MARKETING:1.0",
            "CARD_REGISTRATION:1.0",
            "SUBSCRIPTION_PURCHASE:1.0",
            "SUBSCRIPTION_PURCHASE:1.1",
            "GUEST_LINK_NOTICE_APPROVER:1.0",
            "GUEST_LINK_NOTICE_CUSTOMER:1.0");
    assertThat(rows)
        .allSatisfy(
            row ->
                assertThat(
                        TermsContentHash.of(
                            LegalCatalogFixtures.source(row.termsCode(), row.version())))
                    .as(row.termsCode() + ":" + row.version())
                    .isEqualTo(row.contentHash()));
  }

  @Test
  void UTF_8_바이트의_SHA_256_소문자_16진수다() {
    assertThat(TermsContentHash.of("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }

  @Test
  void CRLF와_CR은_LF로_맞춘_뒤_계산한다() {
    String crlf = LegalSourceFixtures.MARKETING_1_0.replace("\n", "\r\n");
    String cr = LegalSourceFixtures.MARKETING_1_0.replace("\n", "\r");
    assertThat(TermsContentHash.of(crlf)).isEqualTo(LegalSourceFixtures.MARKETING_1_0_HASH);
    assertThat(TermsContentHash.of(cr)).isEqualTo(LegalSourceFixtures.MARKETING_1_0_HASH);
  }

  @Test
  void 마지막_개행이나_줄_끝_공백을_지우지_않아_한_글자라도_다르면_해시가_달라진다() {
    String body = LegalSourceFixtures.MARKETING_1_0;
    assertThat(TermsContentHash.of(body.stripTrailing()))
        .isNotEqualTo(LegalSourceFixtures.MARKETING_1_0_HASH);
    assertThat(TermsContentHash.of(body.replace("오후 9시", "오후 10시")))
        .isNotEqualTo(LegalSourceFixtures.MARKETING_1_0_HASH);
    assertThat(TermsContentHash.of(body.replaceFirst("\n", " \n")))
        .isNotEqualTo(LegalSourceFixtures.MARKETING_1_0_HASH);
  }

  @Test
  void 매일_대조의_실패_코드는_불일치_연결_실패_미게시_순으로_고른다() {
    assertThat(OpsLegalOpsService.failureCode(run(1, 2), 2)).isEqualTo("TERMS_HASH_MISMATCH");
    assertThat(OpsLegalOpsService.failureCode(run(0, 2), 1))
        .isEqualTo("TERMS_DOCUMENT_UNREACHABLE");
    assertThat(OpsLegalOpsService.failureCode(run(0, 2), 0))
        .isEqualTo("TERMS_DOCUMENT_NOT_PUBLISHED");
  }

  private static TermsHashCheckRunResponse run(int mismatch, int error) {
    return new TermsHashCheckRunResponse(null, mismatch, error, List.of());
  }
}
