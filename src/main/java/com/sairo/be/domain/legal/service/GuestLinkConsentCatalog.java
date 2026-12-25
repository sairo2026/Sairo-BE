package com.sairo.be.domain.legal.service;

import com.sairo.be.global.support.HmacSupport;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 비회원 링크 필수 동의 문구의 유일한 원본이다. 해시는 변수를 채우기 전 원문(sourceText)의 SHA-256이며 문구를 바꾸면 버전과 새 마이그레이션도 함께 낸다.
 */
public final class GuestLinkConsentCatalog {

  public static final String VERSION = "1.0";

  public static final String VAR_RETENTION_DAYS = "보관 일수";
  public static final String VAR_OFFICE_NAME = "사무소명";
  public static final String VAR_OPERATOR_NAME = "운영사 상호";
  public static final String VAR_OFFICE_CONTACT = "사무소 업무 연락처";

  public enum Purpose {
    CUSTOMER("GUEST_LINK_CONSENT_CUSTOMER"),
    APPROVER("GUEST_LINK_CONSENT_APPROVER");

    private final String code;

    Purpose(String code) {
      this.code = code;
    }

    public String code() {
      return code;
    }
  }

  public record Item(String code, String label, String text) {}

  public record Copy(
      Purpose purpose,
      String version,
      String title,
      String checkText,
      List<Item> items,
      String sourceText,
      String contentHash) {

    public String purposeCode() {
      return purpose.code();
    }
  }

  private static final String CONTROLLER_TEXT = "{사무소명}이 관리하며 {운영사 상호}가 사무소의 위탁을 받아 보관합니다.";

  private static final Copy CUSTOMER =
      build(
          Purpose.CUSTOMER,
          "고객 링크 개인정보 수집·이용 동의",
          "방문 일정 조율을 위해 아래와 같이 개인정보를 수집·이용하는 데 동의합니다. (필수)",
          List.of(
              new Item("COLLECTED_ITEMS", "받는 항목", "방문 가능한 시간과 입력하신 방문 관련 조건"),
              new Item("PURPOSE", "이용 목적", "방문 일정 조율과 확정 안내"),
              new Item("RETENTION", "보관", "이 링크의 사용 기한이 끝나거나 링크가 폐기된 날부터 {보관 일수}일이 지나면 삭제합니다."),
              new Item("CONTROLLER", "관리 주체", CONTROLLER_TEXT),
              new Item(
                  "REFUSAL",
                  "거부 안내",
                  "동의하지 않으실 수 있으나, 동의하지 않으면 이 링크로 시간을 입력할 수 없습니다."
                      + " 이 경우 {사무소 업무 연락처}로 문의해 주세요.")));

  private static final Copy APPROVER =
      build(
          Purpose.APPROVER,
          "승인자 링크 개인정보 수집·이용 동의",
          "방문 신청 검토와 방문 일정 확정을 위해 아래와 같이 개인정보를 수집·이용하는 데 동의합니다. (필수)",
          List.of(
              new Item("COLLECTED_ITEMS", "받는 항목", "방문 가능한 시간과 방문 조건"),
              new Item("PURPOSE", "이용 목적", "방문 신청을 받을지 판단하고 방문 일정을 확정하는 일"),
              new Item("RETENTION", "보관", "출입승인 기간이 끝난 뒤 {보관 일수}일이 지나면 삭제하거나 개인을 알아볼 수 없게 처리합니다."),
              new Item("CONTROLLER", "관리 주체", CONTROLLER_TEXT),
              new Item(
                  "REFUSAL",
                  "거부 안내",
                  "동의하지 않으실 수 있으나, 동의하지 않으면 이 링크로 승인 응답을 할 수 없습니다."
                      + " 이 경우 링크를 보내 준 사무소에 문의해 주세요.")));

  private GuestLinkConsentCatalog() {}

  public static Copy of(Purpose purpose) {
    return purpose == Purpose.CUSTOMER ? CUSTOMER : APPROVER;
  }

  public static List<Copy> all() {
    return List.of(CUSTOMER, APPROVER);
  }

  /** 값이 null인 변수는 자리 표시를 그대로 둔다. */
  public static String fill(String template, Map<String, String> values) {
    String result = template;
    for (Map.Entry<String, String> entry : values.entrySet()) {
      if (entry.getValue() != null) {
        result = result.replace("{" + entry.getKey() + "}", entry.getValue());
      }
    }
    return result;
  }

  private static Copy build(Purpose purpose, String title, String checkText, List<Item> items) {
    String source =
        checkText
            + "\n"
            + items.stream()
                .map(item -> item.label() + ": " + item.text())
                .collect(Collectors.joining("\n"));
    return new Copy(
        purpose, VERSION, title, checkText, items, source, HmacSupport.sha256Hex(source));
  }
}
