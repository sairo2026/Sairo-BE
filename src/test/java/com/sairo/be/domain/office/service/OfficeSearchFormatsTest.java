package com.sairo.be.domain.office.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class OfficeSearchFormatsTest {

  @Test
  void 시도와_시군구까지만_지역으로_뽑는다() {
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 강남구 테헤란로 1")).isEqualTo("서울특별시 강남구");
    assertThat(OfficeSearchFormats.regionLabel("부산광역시 해운대구 센텀로 10")).isEqualTo("부산광역시 해운대구");
    assertThat(OfficeSearchFormats.regionLabel("경기도 수원시 영통구 광교로 3")).isEqualTo("경기도 수원시 영통구");
    assertThat(OfficeSearchFormats.regionLabel("경기도 양평군 양평읍 1")).isEqualTo("경기도 양평군");
  }

  @Test
  void 시가_한_토큰이고_뒤가_구면_시와_구를_함께_뽑는다() {
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 분당구 정자동 1")).isEqualTo("경기도 성남시 분당구");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 판교로 1")).isEqualTo("경기도 성남시");
  }

  @Test
  void 시군구가_없거나_줄임_시도명이어도_안전한_값을_돌려준다() {
    assertThat(OfficeSearchFormats.regionLabel("세종특별자치시 한누리대로 2130")).isEqualTo("세종특별자치시");
    assertThat(OfficeSearchFormats.regionLabel("서울 강남구 테헤란로 1")).isEqualTo("서울 강남구");
    assertThat(OfficeSearchFormats.regionLabel("서울특별시")).isEqualTo("서울특별시");
  }

  @Test
  void 해석할_수_없는_주소는_빈_문자열이다() {
    assertThat(OfficeSearchFormats.regionLabel(null)).isEmpty();
    assertThat(OfficeSearchFormats.regionLabel("   ")).isEmpty();
    assertThat(OfficeSearchFormats.regionLabel("테헤란로 1")).isEmpty();
  }

  @Test
  void 도로명과_건물번호와_상세_주소는_지역에_들어가지_않는다() {
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 강남구 테헤란로 123 삼성빌딩 4층"))
        .isEqualTo("서울특별시 강남구");
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 중구청로 1")).isEqualTo("서울특별시");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시장로 5")).isEqualTo("경기도");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 분당구 수내구 1")).isEqualTo("경기도 성남시 분당구");
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 강남구 역삼동 123-45")).isEqualTo("서울특별시 강남구");
  }

  @Test
  void 알려진_시도로_시작하지_않거나_시도_토큰이_붙어_있으면_지역이_없다() {
    assertThat(OfficeSearchFormats.regionLabel("대한민국 서울특별시 강남구")).isEmpty();
    assertThat(OfficeSearchFormats.regionLabel("서울특별시강남구 테헤란로 1")).isEmpty();
  }

  @Test
  void 지역_SQL_정규식은_자바와_같은_규칙의_문자열이다() {
    assertThat(OfficeSearchFormats.regionSqlPattern())
        .startsWith("^((?:(?![0-9(])")
        .contains("로|길")
        .doesNotContain("테헤란로");
  }

  @Test
  void 시군구가_아닌_상세_위치와_다섯_글자_이상_토큰은_지역에서_뺀다() {
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 강남구 지하출입구 1")).isEqualTo("서울특별시 강남구");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 지하출입구")).isEqualTo("경기도 성남시");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 분당구")).isEqualTo("경기도 성남시 분당구");
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 지하출입구 1")).isEqualTo("서울특별시");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 지하출입구 분당구")).isEqualTo("경기도 성남시");
  }

  @Test
  void 다섯_글자_정상_구는_지역에_넣고_입구_출구_계열_토큰은_뺀다() {
    assertThat(OfficeSearchFormats.regionLabel("경상남도 창원시 마산합포구 해안대로 1"))
        .isEqualTo("경상남도 창원시 마산합포구");
    assertThat(OfficeSearchFormats.regionLabel("경상남도 창원시 마산회원구 3.15대로 2"))
        .isEqualTo("경상남도 창원시 마산회원구");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 지하출입구")).isEqualTo("경기도 성남시");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 출입구")).isEqualTo("경기도 성남시");
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 진입구 1")).isEqualTo("경기도 성남시");
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 지하출구")).isEqualTo("서울특별시");
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 입구 1")).isEqualTo("서울특별시");
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 강남구 출입구 1")).isEqualTo("서울특별시 강남구");
  }

  @Test
  void 시도가_생략된_주소는_시군구_토큰부터_지역으로_뽑는다() {
    assertThat(OfficeSearchFormats.regionLabel("성남시 분당구 정자동 1")).isEqualTo("성남시 분당구");
    assertThat(OfficeSearchFormats.regionLabel("강남구 테헤란로 1")).isEqualTo("강남구");
    assertThat(OfficeSearchFormats.regionLabel("양평군 양평읍 1")).isEqualTo("양평군");
    assertThat(OfficeSearchFormats.regionLabel("창원시 마산합포구 해안대로 1")).isEqualTo("창원시 마산합포구");
    assertThat(OfficeSearchFormats.regionLabel("성남시 판교로 1")).isEqualTo("성남시");
  }

  @Test
  void 시도가_생략되고_첫_토큰이_시군구가_아니거나_출입구_계열이면_지역이_없다() {
    assertThat(OfficeSearchFormats.regionLabel("테헤란로 1")).isEmpty();
    assertThat(OfficeSearchFormats.regionLabel("지하출입구 1")).isEmpty();
    assertThat(OfficeSearchFormats.regionLabel("출입구 성남시")).isEmpty();
    assertThat(OfficeSearchFormats.regionLabel("성남시장로 5")).isEmpty();
    assertThat(OfficeSearchFormats.regionLabel("테헤란로테헤란구 1")).isEmpty();
  }

  @Test
  void 지역_비교용_문자열은_첫_도로명_숫자_괄호_토큰_앞까지의_접두다() {
    assertThat(OfficeSearchFormats.regionSearchText("경기도 성남시 분당구 정자동 1"))
        .isEqualTo("경기도 성남시 분당구 정자동");
    assertThat(OfficeSearchFormats.regionSearchText("성남시 분당구 정자동 1")).isEqualTo("성남시 분당구 정자동");
    assertThat(OfficeSearchFormats.regionSearchText("세종특별자치시 조치원읍 신흥로 1"))
        .isEqualTo("세종특별자치시 조치원읍");
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 성동구 성수동1가 656"))
        .isEqualTo("서울특별시 성동구 성수동1가");
    assertThat(OfficeSearchFormats.regionSearchText("경기도 양평군 양평읍 1")).isEqualTo("경기도 양평군 양평읍");
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 강남구 삼성빌딩 4층"))
        .isEqualTo("서울특별시 강남구 삼성빌딩");
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 강남구 역삼동 (역삼동)"))
        .isEqualTo("서울특별시 강남구 역삼동 역삼동");
  }

  @Test
  void 지역_비교용_문자열은_주소_속_첫_괄호_안_첫_조각을_접두에_이어_붙인다() {
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 강남구 테헤란로 1 (역삼동)"))
        .isEqualTo("서울특별시 강남구 역삼동");
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 강남구 테헤란로 1 (역삼동, 현대빌딩)"))
        .isEqualTo("서울특별시 강남구 역삼동");
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 강남구 테헤란로 1 (역삼동) (별관)"))
        .isEqualTo("서울특별시 강남구 역삼동");
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 강남구 테헤란로 1 ( 역삼동 )"))
        .isEqualTo("서울특별시 강남구 역삼동");
    assertThat(OfficeSearchFormats.regionSearchText("(역삼동) 서울특별시")).isEqualTo("역삼동");
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 강남구 테헤란로 1 (역삼동)")).isEqualTo("서울특별시 강남구");
    assertThat(OfficeSearchFormats.regionParenSqlPattern()).startsWith("\\(");
  }

  @Test
  void 지역_비교용_문자열은_도로명과_번호와_출입구_계열을_뺀다() {
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 강남구 테헤란로 1")).isEqualTo("서울특별시 강남구");
    assertThat(OfficeSearchFormats.regionSearchText("경기도 성남시 분당구 테헤란로12길 5"))
        .isEqualTo("경기도 성남시 분당구");
    assertThat(OfficeSearchFormats.regionSearchText("경상남도 창원시 마산합포구 해안대로 1"))
        .isEqualTo("경상남도 창원시 마산합포구");
    assertThat(OfficeSearchFormats.regionSearchText("경상남도 창원시 마산회원구 3.15대로 2"))
        .isEqualTo("경상남도 창원시 마산회원구");
    assertThat(OfficeSearchFormats.regionSearchText("경기도 성남시 지하출입구 1")).isEqualTo("경기도 성남시");
    assertThat(OfficeSearchFormats.regionSearchText("테헤란로 1")).isEmpty();
    assertThat(OfficeSearchFormats.regionSearchText("1 서울특별시")).isEmpty();
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시 강남구 테헤란로 1 ()")).isEqualTo("서울특별시 강남구");
    assertThat(OfficeSearchFormats.regionSearchText(null)).isEmpty();
    assertThat(OfficeSearchFormats.regionSearchText("서울특별시  강남구   역삼동   1"))
        .isEqualTo("서울특별시 강남구 역삼동");
  }

  @Test
  void 표시용_지역에는_읍면동리를_넣지_않는다() {
    assertThat(OfficeSearchFormats.regionLabel("경기도 성남시 분당구 정자동 1")).isEqualTo("경기도 성남시 분당구");
    assertThat(OfficeSearchFormats.regionLabel("성남시 분당구 정자동 1")).isEqualTo("성남시 분당구");
    assertThat(OfficeSearchFormats.regionLabel("경기도 양평군 양평읍 1")).isEqualTo("경기도 양평군");
  }

  @Test
  void 구_다음에는_세_번째_행정구역을_받지_않는다() {
    assertThat(OfficeSearchFormats.regionLabel("서울특별시 강남구 출입구 1")).isEqualTo("서울특별시 강남구");
    assertThat(OfficeSearchFormats.regionLabel("경기도 양평군 양평구 1")).isEqualTo("경기도 양평군");
  }

  @Test
  void 주소의_공백과_제어문자는_정리한_뒤_지역을_뽑는다() {
    assertThat(OfficeSearchFormats.regionLabel("  서울특별시\t강남구\n테헤란로 1 ")).isEqualTo("서울특별시 강남구");
  }

  @Test
  void 개설등록번호는_뒤_네_자리만_남기고_구분자는_유지한다() {
    assertThat(OfficeSearchFormats.maskLicenseNumber("11680-2020-00123"))
        .isEqualTo("*****-****-*0123");
    assertThat(OfficeSearchFormats.maskLicenseNumber("서울-2020-0001")).isEqualTo("**-****-0001");
    assertThat(OfficeSearchFormats.maskLicenseNumber("12345")).isEqualTo("*2345");
  }

  @Test
  void 네_자리_이하_번호는_전부_가린다() {
    assertThat(OfficeSearchFormats.maskLicenseNumber("1234")).isEqualTo("****");
    assertThat(OfficeSearchFormats.maskLicenseNumber("12")).isEqualTo("**");
    assertThat(OfficeSearchFormats.maskLicenseNumber("")).isEmpty();
    assertThat(OfficeSearchFormats.maskLicenseNumber(null)).isEmpty();
  }

  @Test
  void 마스킹_결과에는_앞자리가_남지_않는다() {
    String masked = OfficeSearchFormats.maskLicenseNumber("11680-2020-00123");

    assertThat(masked).doesNotContain("11680").doesNotContain("2020").doesNotContain("00123");
    assertThat(masked).endsWith("0123");
  }

  @Test
  void 검색어는_제어문자와_연속_공백을_한_칸으로_줄이고_앞뒤를_자른다() {
    assertThat(OfficeSearchFormats.normalizeKeyword("  강남 \t\n 부동산\u0000\u200b "))
        .isEqualTo("강남 부동산");
    assertThat(OfficeSearchFormats.normalizeKeyword(null)).isEmpty();
    assertThat(OfficeSearchFormats.normalizeKeyword("\u0001\u0002")).isEmpty();
  }

  @Test
  void 검색어_길이는_코드포인트_기준으로_센다() {
    assertThat(OfficeSearchFormats.keywordLength("강남")).isEqualTo(2);
    assertThat(OfficeSearchFormats.keywordLength("a\uD83D\uDE00")).isEqualTo(2);
  }

  @Test
  void 숫자와_하이픈과_공백만_있으면_번호로_본다() {
    assertThat(OfficeSearchFormats.looksLikeNumber("123-45-67890")).isTrue();
    assertThat(OfficeSearchFormats.looksLikeNumber("12 34")).isTrue();
    assertThat(OfficeSearchFormats.looksLikeNumber("1등부동산")).isFalse();
    assertThat(OfficeSearchFormats.looksLikeNumber("강남")).isFalse();
    assertThat(OfficeSearchFormats.looksLikeNumber("")).isFalse();
  }

  @Test
  void LIKE_특수문자는_이스케이프한다() {
    assertThat(OfficeSearchFormats.escapeLike("a%b_c\\d")).isEqualTo("a\\%b\\_c\\\\d");
  }
}
