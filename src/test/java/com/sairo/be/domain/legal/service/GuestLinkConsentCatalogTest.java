package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.legal.service.GuestLinkConsentCatalog.Copy;
import com.sairo.be.domain.legal.service.GuestLinkConsentCatalog.Purpose;
import com.sairo.be.domain.ops.service.TermsContentHash;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class GuestLinkConsentCatalogTest {

  private static final String MIGRATION = "db/migration/V124__add_guest_link_consent_terms.sql";

  @Test
  void 목적_코드와_버전은_정해진_값이다() {
    assertThat(Purpose.CUSTOMER.code()).isEqualTo("GUEST_LINK_CONSENT_CUSTOMER");
    assertThat(Purpose.APPROVER.code()).isEqualTo("GUEST_LINK_CONSENT_APPROVER");
    assertThat(GuestLinkConsentCatalog.VERSION).isEqualTo("1.0");
    assertThat(GuestLinkConsentCatalog.all()).hasSize(2);
  }

  @Test
  void 해시는_변수를_채우기_전_원문의_SHA_256이며_약관_원문_대조_규칙과_같다() {
    for (Copy copy : GuestLinkConsentCatalog.all()) {
      assertThat(copy.contentHash()).matches("[0-9a-f]{64}");
      assertThat(copy.contentHash()).isEqualTo(TermsContentHash.of(copy.sourceText()));
      assertThat(copy.sourceText()).doesNotContain("\r");
    }
    assertThat(GuestLinkConsentCatalog.of(Purpose.CUSTOMER).contentHash())
        .isNotEqualTo(GuestLinkConsentCatalog.of(Purpose.APPROVER).contentHash());
  }

  @Test
  void 마이그레이션이_넣는_코드_버전_해시가_코드의_카탈로그와_같다() throws IOException {
    String sql = read(MIGRATION);
    for (Copy copy : GuestLinkConsentCatalog.all()) {
      Matcher row =
          Pattern.compile(
                  "\\('"
                      + copy.purposeCode()
                      + "', '"
                      + copy.version()
                      + "', [^;]*?'([0-9a-f]{64})'")
              .matcher(sql);
      assertThat(row.find()).as(copy.purposeCode()).isTrue();
      assertThat(row.group(1)).as(copy.purposeCode()).isEqualTo(copy.contentHash());
    }
  }

  @Test
  void 마이그레이션이_넣는_고지_1_1_해시가_게시_원문_사본의_해시와_같다() throws IOException {
    String sql = read(MIGRATION);
    for (String code :
        java.util.List.of("GUEST_LINK_NOTICE_APPROVER", "GUEST_LINK_NOTICE_CUSTOMER")) {
      Matcher row =
          Pattern.compile("\\('" + code + "', '1\\.1', [^;]*?'([0-9a-f]{64})'").matcher(sql);
      assertThat(row.find()).as(code).isTrue();
      assertThat(row.group(1))
          .as(code)
          .isEqualTo(
              TermsContentHash.of(
                  com.sairo.be.support.fixture.LegalCatalogSources.of(code, "1.1")));
    }
  }

  @Test
  void 마이그레이션은_표나_열을_바꾸지_않고_데이터만_넣는다() throws IOException {
    String sql = read(MIGRATION).toUpperCase();
    assertThat(sql).contains("INSERT INTO TERMS_CATALOG");
    assertThat(sql).doesNotContain("ALTER TABLE", "CREATE TABLE", "DROP ", "UPDATE ", "DELETE ");
    assertThat(sql).contains("ON CONFLICT (TERMS_CODE, TERMS_VERSION) DO NOTHING");
  }

  @Test
  void 고객용_문구는_확정안과_같다() {
    Copy copy = GuestLinkConsentCatalog.of(Purpose.CUSTOMER);
    assertThat(copy.checkText()).isEqualTo("방문 일정 조율을 위해 아래와 같이 개인정보를 수집·이용하는 데 동의합니다. (필수)");
    assertThat(copy.items())
        .extracting(GuestLinkConsentCatalog.Item::label)
        .containsExactly("받는 항목", "이용 목적", "보관", "관리 주체", "거부 안내");
    assertThat(texts(copy))
        .containsExactly(
            "방문 가능한 시간과 입력하신 방문 관련 조건",
            "방문 일정 조율과 확정 안내",
            "이 링크의 사용 기한이 끝나거나 링크가 폐기된 날부터 {보관 일수}일이 지나면 삭제합니다.",
            "{사무소명}이 관리하며 {운영사 상호}가 사무소의 위탁을 받아 보관합니다.",
            "동의하지 않으실 수 있으나, 동의하지 않으면 이 링크로 시간을 입력할 수 없습니다." + " 이 경우 {사무소 업무 연락처}로 문의해 주세요.");
  }

  @Test
  void 승인자용_문구는_확정안과_같다() {
    Copy copy = GuestLinkConsentCatalog.of(Purpose.APPROVER);
    assertThat(copy.checkText())
        .isEqualTo("방문 신청 검토와 방문 일정 확정을 위해 아래와 같이 개인정보를 수집·이용하는 데 동의합니다. (필수)");
    assertThat(texts(copy))
        .containsExactly(
            "방문 가능한 시간과 방문 조건",
            "방문 신청을 받을지 판단하고 방문 일정을 확정하는 일",
            "출입승인 기간이 끝난 뒤 {보관 일수}일이 지나면 삭제하거나 개인을 알아볼 수 없게 처리합니다.",
            "{사무소명}이 관리하며 {운영사 상호}가 사무소의 위탁을 받아 보관합니다.",
            "동의하지 않으실 수 있으나, 동의하지 않으면 이 링크로 승인 응답을 할 수 없습니다." + " 이 경우 링크를 보내 준 사무소에 문의해 주세요.");
  }

  @Test
  void 변수는_값이_있는_것만_채우고_null은_자리_표시를_남긴다() {
    Map<String, String> values = new HashMap<>();
    values.put(GuestLinkConsentCatalog.VAR_RETENTION_DAYS, "90");
    values.put(GuestLinkConsentCatalog.VAR_OFFICE_NAME, null);
    String filled = GuestLinkConsentCatalog.fill("{사무소명}은 {보관 일수}일 보관합니다. {보관 일수}", values);
    assertThat(filled).isEqualTo("{사무소명}은 90일 보관합니다. 90");
  }

  private static java.util.List<String> texts(Copy copy) {
    return copy.items().stream().map(GuestLinkConsentCatalog.Item::text).toList();
  }

  private static String read(String path) throws IOException {
    try (InputStream in =
        GuestLinkConsentCatalogTest.class.getClassLoader().getResourceAsStream(path)) {
      assertThat(in).as(path).isNotNull();
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
