package com.sairo.be.global.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PgProvenanceTest {

  private static final PgProvenance TEST_A = new PgProvenance(PgEnvironment.TEST, "mid-a", "ref-a");

  @Test
  void UNKNOWN은_상점과_지문을_갖지_않는다() {
    assertThatThrownBy(() -> new PgProvenance(PgEnvironment.UNKNOWN, "mid-a", null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(PgProvenance.of(null, "mid-a", "ref-a")).isEqualTo(PgProvenance.UNKNOWN);
    assertThat(PgProvenance.UNKNOWN.isKnown()).isFalse();
  }

  @Test
  void 알려진_출처는_자격증명_지문이_있어야_하고_LIVE는_상점도_있어야_한다() {
    assertThatThrownBy(() -> new PgProvenance(PgEnvironment.TEST, "mid-a", " "))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PgProvenance(PgEnvironment.LIVE, null, "ref-live"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new PgProvenance(PgEnvironment.TEST, " ", "ref-a").merchantId()).isNull();
  }

  @Test
  void UNKNOWN은_어떤_출처와도_같은_상점이_아니다() {
    assertThat(PgProvenance.UNKNOWN.sameMerchantAs(TEST_A)).isFalse();
    assertThat(TEST_A.sameMerchantAs(PgProvenance.UNKNOWN)).isFalse();
    assertThat(PgProvenance.UNKNOWN.sameMerchantAs(PgProvenance.UNKNOWN)).isFalse();
  }

  @Test
  void TEST와_LIVE는_상점과_지문이_같아도_섞지_않는다() {
    PgProvenance live = new PgProvenance(PgEnvironment.LIVE, "mid-a", "ref-a");

    assertThat(TEST_A.sameMerchantAs(live)).isFalse();
    assertThat(live.sameMerchantAs(TEST_A)).isFalse();
  }

  @Test
  void 둘_다_상점을_알면_상점으로_가리고_한쪽이라도_모르면_지문으로_가린다() {
    PgProvenance rotatedKey = new PgProvenance(PgEnvironment.TEST, "mid-a", "ref-rotated");
    PgProvenance otherMerchant = new PgProvenance(PgEnvironment.TEST, "mid-b", "ref-a");
    PgProvenance noMerchantSameKey = new PgProvenance(PgEnvironment.TEST, null, "ref-a");
    PgProvenance noMerchantOtherKey = new PgProvenance(PgEnvironment.TEST, null, "ref-b");

    assertThat(TEST_A.sameMerchantAs(rotatedKey)).isTrue();
    assertThat(TEST_A.sameMerchantAs(otherMerchant)).isFalse();
    assertThat(TEST_A.sameMerchantAs(noMerchantSameKey)).isTrue();
    assertThat(TEST_A.sameMerchantAs(noMerchantOtherKey)).isFalse();
  }

  @Test
  void 응답의_상점은_비어_있는_상점만_채우고_어긋나면_null이다() {
    PgProvenance noMerchant = new PgProvenance(PgEnvironment.TEST, null, "ref-a");

    assertThat(noMerchant.withReportedMerchant("mid-a")).isEqualTo(TEST_A);
    assertThat(TEST_A.withReportedMerchant("mid-a")).isEqualTo(TEST_A);
    assertThat(TEST_A.withReportedMerchant(null)).isEqualTo(TEST_A);
    assertThat(TEST_A.withReportedMerchant("mid-b")).isNull();
    assertThat(PgProvenance.UNKNOWN.withReportedMerchant("mid-a")).isEqualTo(PgProvenance.UNKNOWN);
    assertThat(TEST_A.conflictsWithReportedMerchant("mid-b")).isTrue();
    assertThat(TEST_A.conflictsWithReportedMerchant(null)).isFalse();
    assertThat(noMerchant.conflictsWithReportedMerchant("mid-b")).isFalse();
  }
}
