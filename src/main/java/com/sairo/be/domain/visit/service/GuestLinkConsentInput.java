package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.FieldErrorCode;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** 비회원 링크 제출 본문의 privacyConsent 객체를 읽는다. 동의 문구는 요청에 싣지 않고 버전만 받는다. */
public final class GuestLinkConsentInput {

  public static final String FIELD = "privacyConsent";
  private static final Set<String> KEYS = Set.of("copyVersion", "accepted");

  public record Claim(String copyVersion) {}

  private GuestLinkConsentInput() {}

  public static Claim parse(JsonNode body) {
    if (CustomerInput.isNull(body, FIELD)) {
      throw CustomerInput.invalid(FIELD, FieldErrorCode.REQUIRED, "개인정보 수집·이용 동의가 필요합니다.");
    }
    JsonNode consent = body.get(FIELD);
    if (!consent.isObject()) {
      throw CustomerInput.invalid(FIELD, FieldErrorCode.TYPE_MISMATCH, "JSON 객체여야 합니다.");
    }
    for (String name : consent.propertyNames()) {
      if (!KEYS.contains(name)) {
        throw CustomerInput.invalid(
            FIELD + "." + name, FieldErrorCode.NOT_ALLOWED, "허용되지 않는 필드입니다.");
      }
    }
    if (CustomerInput.isNull(consent, "accepted")) {
      throw CustomerInput.invalid(
          FIELD + ".accepted", FieldErrorCode.REQUIRED, "개인정보 수집·이용 동의에 체크해야 합니다.");
    }
    JsonNode accepted = consent.get("accepted");
    if (!accepted.isBoolean()) {
      throw CustomerInput.invalid(
          FIELD + ".accepted", FieldErrorCode.TYPE_MISMATCH, "true 또는 false여야 합니다.");
    }
    if (!accepted.booleanValue()) {
      throw CustomerInput.invalid(
          FIELD + ".accepted", FieldErrorCode.REQUIRED, "개인정보 수집·이용 동의에 체크해야 합니다.");
    }
    if (CustomerInput.isNull(consent, "copyVersion")) {
      throw CustomerInput.invalid(FIELD + ".copyVersion", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    JsonNode version = consent.get("copyVersion");
    if (!version.isString()) {
      throw CustomerInput.invalid(
          FIELD + ".copyVersion", FieldErrorCode.TYPE_MISMATCH, "문자열이어야 합니다.");
    }
    String value = version.asString();
    if (value.isBlank() || value.length() > 50) {
      throw CustomerInput.invalid(
          FIELD + ".copyVersion", FieldErrorCode.INVALID_FORMAT, "문구 버전 형식이 올바르지 않습니다.");
    }
    return new Claim(value);
  }
}
