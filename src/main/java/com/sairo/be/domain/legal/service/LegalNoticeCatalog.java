package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class LegalNoticeCatalog {

  public static final String VERSION = "2026-12-24.v1";

  // 제목, 본문, 확인 항목 문구를 이 구분자로 이어 붙인 UTF-8 바이트의 SHA-256이 내용 해시다. 문구에는 나올 수 없는 제어 문자다.
  static final String SEPARATOR = "\u001F";

  public record LegalNotice(
      LegalNoticeRoute route,
      String version,
      String title,
      String body,
      String confirmText,
      String contentHash) {

    public String itemCode() {
      return route.itemCode();
    }
  }

  private static final String STAFF_ACCOUNT_BODY =
      "직원 계정은 사이로 서비스를 이용하는 권한입니다. 공인중개사 자격이나 중개행위 권한을 주지 않습니다."
          + " 실제 업무 범위는 관계 법령과 사무소 대표의 지시를 따릅니다.";

  private static final Map<LegalNoticeRoute, LegalNotice> NOTICES = build();

  private LegalNoticeCatalog() {}

  public static List<LegalNotice> all() {
    return Arrays.stream(LegalNoticeRoute.values()).map(NOTICES::get).toList();
  }

  public static LegalNotice of(LegalNoticeRoute route) {
    return NOTICES.get(route);
  }

  public static String hash(String title, String body, String confirmText) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(
                  (title + SEPARATOR + body + SEPARATOR + confirmText)
                      .getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256을 쓸 수 없습니다.", e);
    }
  }

  private static Map<LegalNoticeRoute, LegalNotice> build() {
    Map<LegalNoticeRoute, LegalNotice> notices = new EnumMap<>(LegalNoticeRoute.class);
    add(
        notices,
        LegalNoticeRoute.SIGNUP,
        "서비스 이용 권한 안내",
        "사이로는 공인중개사무소의 업무와 정보 관리를 돕는 소프트웨어 서비스입니다."
            + " 이용자를 대신해 부동산 중개행위를 하거나 공인중개사 자격을 부여하지 않습니다."
            + " 사이로에서 정해지는 계정 역할(대표·직원)과 기능 이용 권한은 법에 따른 중개행위 권한과 별개입니다.",
        "위 내용을 확인했습니다.");
    add(
        notices,
        LegalNoticeRoute.OFFICE_REGISTER,
        "사무소 대표 안내",
        "사무소 대표는 공인중개사법 등 관계 법령에 따른 의무를 지킬 책임이 있습니다."
            + " 직원의 고용 신고, 법으로 정한 인원 제한, 직원의 업무 범위 관리가 여기에 포함됩니다."
            + " 직원의 업무상 행위에 대한 책임은 사무소 대표에게 있을 수 있습니다."
            + " 사이로는 고용 신고를 대신하거나 직원의 자격·인원 제한을 확인하거나 보증하지 않습니다.",
        "사무소 대표로서 위 내용을 확인했습니다.");
    add(notices, LegalNoticeRoute.STAFF_REQUEST, "직원 계정 안내", STAFF_ACCOUNT_BODY, "위 내용을 확인했습니다.");
    add(notices, LegalNoticeRoute.INVITE_ACCEPT, "직원 계정 안내", STAFF_ACCOUNT_BODY, "위 내용을 확인했습니다.");
    add(
        notices,
        LegalNoticeRoute.STAFF_APPROVE,
        "직원 승인 안내",
        "승인하면 이 직원은 사무소의 고객·매물 정보를 이용할 수 있고 사무소 등록 정보도 볼 수 있습니다."
            + " 직원의 자격, 고용 신고, 업무 범위를 관리할 책임은 사무소에 있으며 사이로는 이를 확인하지 않습니다.",
        "위 내용을 확인했습니다.");
    add(
        notices,
        LegalNoticeRoute.EXISTING_USER_NOTICE,
        "계정 역할 변경 안내",
        "사이로의 계정 역할이 대표와 직원 두 가지로 단순해졌습니다."
            + " 기존에 입력된 자격·고용 관련 기록은 삭제되지 않으며 대표만 볼 수 있습니다."
            + " 사이로의 계정 역할은 소프트웨어 이용 권한이며 법적 자격이나 중개행위 권한과 별개입니다.",
        "확인");
    return Map.copyOf(notices);
  }

  private static void add(
      Map<LegalNoticeRoute, LegalNotice> notices,
      LegalNoticeRoute route,
      String title,
      String body,
      String confirmText) {
    notices.put(
        route,
        new LegalNotice(route, VERSION, title, body, confirmText, hash(title, body, confirmText)));
  }
}
