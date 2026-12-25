package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.visit.service.ApproverConditionParser.Mode;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GuestLinkConsentInputTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private static JsonNode body(String consent) {
    return MAPPER.readTree("{\"acknowledgedNoticeVersion\":\"1.0\"" + consent + "}");
  }

  private static void assertFieldError(String json, String field, FieldErrorCode code) {
    assertThatThrownBy(() -> GuestLinkConsentInput.parse(body(json)))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
              assertThat(e.getFieldErrors()).hasSize(1);
              assertThat(e.getFieldErrors().get(0).field()).isEqualTo(field);
              assertThat(e.getFieldErrors().get(0).code()).isEqualTo(code);
            });
  }

  @Test
  void 동의_객체가_정상이면_문구_버전을_돌려준다() {
    GuestLinkConsentInput.Claim claim =
        GuestLinkConsentInput.parse(
            body(",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":true}"));
    assertThat(claim.copyVersion()).isEqualTo("1.0");
  }

  @Test
  void 동의_객체가_없거나_null이면_필수_오류다() {
    assertFieldError("", "privacyConsent", FieldErrorCode.REQUIRED);
    assertFieldError(",\"privacyConsent\":null", "privacyConsent", FieldErrorCode.REQUIRED);
  }

  @Test
  void 동의_객체가_객체가_아니면_형식_오류다() {
    assertFieldError(",\"privacyConsent\":true", "privacyConsent", FieldErrorCode.TYPE_MISMATCH);
    assertFieldError(",\"privacyConsent\":\"1.0\"", "privacyConsent", FieldErrorCode.TYPE_MISMATCH);
  }

  @Test
  void accepted가_없거나_false이면_필수_오류다() {
    assertFieldError(
        ",\"privacyConsent\":{\"copyVersion\":\"1.0\"}",
        "privacyConsent.accepted",
        FieldErrorCode.REQUIRED);
    assertFieldError(
        ",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":false}",
        "privacyConsent.accepted",
        FieldErrorCode.REQUIRED);
    assertFieldError(
        ",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":null}",
        "privacyConsent.accepted",
        FieldErrorCode.REQUIRED);
  }

  @Test
  void accepted가_불리언이_아니면_형식_오류다() {
    assertFieldError(
        ",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":\"true\"}",
        "privacyConsent.accepted",
        FieldErrorCode.TYPE_MISMATCH);
  }

  @Test
  void 문구_버전이_없거나_형식이_틀리면_거절한다() {
    assertFieldError(
        ",\"privacyConsent\":{\"accepted\":true}",
        "privacyConsent.copyVersion",
        FieldErrorCode.REQUIRED);
    assertFieldError(
        ",\"privacyConsent\":{\"copyVersion\":1,\"accepted\":true}",
        "privacyConsent.copyVersion",
        FieldErrorCode.TYPE_MISMATCH);
    assertFieldError(
        ",\"privacyConsent\":{\"copyVersion\":\" \",\"accepted\":true}",
        "privacyConsent.copyVersion",
        FieldErrorCode.INVALID_FORMAT);
  }

  @Test
  void 동의_객체에_허용되지_않는_필드가_있으면_거절한다() {
    assertFieldError(
        ",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":true,\"purposeCode\":\"X\"}",
        "privacyConsent.purposeCode",
        FieldErrorCode.NOT_ALLOWED);
    assertFieldError(
        ",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":true,\"name\":\"홍길동\"}",
        "privacyConsent.name",
        FieldErrorCode.NOT_ALLOWED);
  }

  @Test
  void 조건_저장과_영향_미리보기_본문은_동의_필드를_허용하지만_대리_입력은_허용하지_않는다() {
    String base =
        "{\"appliesFrom\":\"2030-01-01T00:00:00+09:00\",\"appliesUntil\":\"2030-03-01T00:00:00+09:00\","
            + "\"windows\":[{\"windowType\":\"WEEKDAY\",\"weekday\":1,\"startsTime\":\"09:00\","
            + "\"endsTime\":\"10:00\",\"isException\":false}]";
    String consent = ",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":true}";
    JsonNode save =
        MAPPER.readTree(
            base
                + ",\"impactAcknowledged\":false,\"acknowledgedNoticeVersion\":\"1.0\""
                + consent
                + "}");
    JsonNode preview = MAPPER.readTree(base + consent + "}");
    JsonNode proxy = MAPPER.readTree(base + ",\"impactAcknowledged\":false" + consent + "}");

    assertThat(ApproverConditionParser.parse(save, Mode.LINK_SAVE).spec().windows()).hasSize(1);
    assertThat(ApproverConditionParser.parse(preview, Mode.LINK_PREVIEW).spec().windows())
        .hasSize(1);
    assertThatThrownBy(() -> ApproverConditionParser.parse(proxy, Mode.PROXY))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getFieldErrors().get(0).field()).isEqualTo("privacyConsent");
              assertThat(e.getFieldErrors().get(0).code()).isEqualTo(FieldErrorCode.NOT_ALLOWED);
            });
  }
}
