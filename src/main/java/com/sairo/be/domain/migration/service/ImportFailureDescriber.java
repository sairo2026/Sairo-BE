package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.response.ImportRowResultsResponse.Issue;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ImportFailureDescriber {

  private static final Pattern ISSUE =
      Pattern.compile("^([A-Z][A-Z_]*)(?:[(]([A-Za-z]+)[)])?: (.*)$", Pattern.DOTALL);

  private static final Map<String, String> FIX =
      Map.ofEntries(
          Map.entry("REQUIRED_VALUE_MISSING", "칸이 비어 있습니다. 값을 입력해 주세요."),
          Map.entry("RESERVED_SOURCE_ID", "다른 번호로 바꾸거나 칸을 비워 주세요. 비우면 사이로가 번호를 붙입니다."),
          Map.entry("HTML_NOT_ALLOWED", "'<', '>' 같은 태그 문자를 지우고 일반 글자만 입력해 주세요."),
          Map.entry("VALUE_TOO_LONG", "글자 수를 줄여 주세요."),
          Map.entry(
              "SENSITIVE_DATA_DETECTED",
              "이 줄은 이전되지 않습니다. 이 줄의 해당 숫자를 지워 고친 뒤 '실패한 줄 다시 처리'를 눌러 주세요. 파일 전체를 다시 올리면 이미 이전된"
                  + " 고객·매물이 중복될 수 있습니다."),
          Map.entry(
              "PHONE_LEADING_ZERO_MISSING",
              "원본과 대조해 전화번호가 맞으면 올바른 번호로 고치고, 전화번호가 아니면 그 숫자를 지운 뒤 다시 처리해 주세요."),
          Map.entry("INVALID_PHONE_FORMAT", "010-1234-5678 형식의 번호로 고쳐 주세요."),
          Map.entry("INVALID_EMAIL_FORMAT", "name@example.com 형식으로 고쳐 주세요."),
          Map.entry("INVALID_DATE", "2026-01-31 형식의 실제 있는 날짜로 고쳐 주세요."),
          Map.entry("INVALID_NUMBER", "숫자만 입력해 주세요. 단위는 평, ㎡, 만원, 원만 붙일 수 있습니다."),
          Map.entry("AMOUNT_UNIT_UNCLEAR", "50000원이나 5만원처럼 칸에 단위까지 적어 주세요."),
          Map.entry("AMOUNT_NOT_WHOLE_WON", "원본과 대조해 원 단위까지 정확한 금액을 적어 주세요."),
          Map.entry("OUT_OF_RANGE", "허용 범위 안의 값으로 고쳐 주세요."),
          Map.entry("MOVE_IN_CONFLICT", "입주일 협의 가능 여부를 아니오로 바꾸거나 입주 가능일을 비워 주세요."),
          Map.entry(
              "EXTRA_INFO_TOO_LONG",
              "같은 줄을 고치려면 원본 파일의 해당 칸을 고쳐 다시 올리거나(실패한 줄만 내려받아 고칠 수 있습니다), 필요 없는 열이면 이전 설정에서 '제외'로"
                  + " 바꿔 주세요."),
          Map.entry(
              "EXTRA_INFO_SENSITIVE",
              "같은 줄을 고치려면 앱에서 해당 칸을 고치거나, 원본 파일의 해당 칸을 지우거나 올바른 값으로 바꿔 다시 올려 주세요(내려받은 파일의 가려진 칸은"
                  + " 그대로 올리지 말고 비우거나 바꿔 주세요). 필요 없는 열이면 이전 설정에서 '제외'로 바꿔 주세요."),
          Map.entry(
              "EXTRA_INFO_HTML",
              "같은 줄을 고치려면 원본 파일의 해당 칸을 고쳐 다시 올리거나(실패한 줄만 내려받아 고칠 수 있습니다), 필요 없는 열이면 이전 설정에서 '제외'로"
                  + " 바꿔 주세요."),
          Map.entry(
              "PROPERTY_NOT_FOUND", "매물을 먼저 등록하거나 가져온 뒤 다시 처리하거나, 매물 번호나 주소를 등록된 매물과 똑같이 고쳐 주세요."),
          Map.entry("PROPERTY_AMBIGUOUS", "상세주소나 원본 매물 번호를 넣어 매물 하나를 가리키게 해 주세요."),
          Map.entry(
              "CUSTOMER_LINK_REQUIRED",
              "계약은 저장했습니다. 고객을 등록하거나 가져온 뒤 다시 처리하면 이어집니다. 번호나 연락처가 틀렸으면 고쳐 주세요."),
          Map.entry("INVALID_DEAL_TYPE", "매매, 전세, 월세 중 하나로 고쳐 주세요."),
          Map.entry("MULTIPLE_DEAL_TYPES", "거래유형 하나와 그 금액만 남겨 주세요. 나머지 거래는 매물 화면에서 더할 수 있습니다."),
          Map.entry("DEAL_VALUE_MISMATCH", "거래유형을 바꾸거나 이 칸을 비워 주세요."),
          Map.entry("MANAGER_NOT_FOUND", "사무소 직원의 이름과 똑같이 고치거나 칸을 비워 주세요."),
          Map.entry("MANAGER_AMBIGUOUS", "이름이 같은 직원이 있어 칸을 비우고, 가져온 뒤 매물 화면에서 담당자를 정해 주세요."),
          Map.entry("MANAGER_UNAVAILABLE", "대표나 중개사 직원의 이름으로 고치거나 칸을 비워 주세요."),
          Map.entry("MANAGER_CHANGED", "담당자 이름을 확인한 뒤 다시 처리하거나 칸을 비워 주세요."),
          Map.entry("CONTRACT_END_UNCLEAR", "끝난 계약이면 '종료 여부'에 예를, 계속되는 계약이면 아니오를 적어 주세요."),
          Map.entry(
              "CONTRACT_END_DATE_REQUIRED",
              "실제 종료일을 적거나, 만기일(매매는 잔금일)을 종료일로 쓸 줄을 골라 한 번에 적용해 주세요."),
          Map.entry("CONTRACT_VALUE_MISMATCH", "거래유형을 바꾸거나 이 칸을 비워 주세요."),
          Map.entry("LEASE_PERIOD_REVERSED", "임대 시작일과 만기일을 확인해 고쳐 주세요."),
          Map.entry("SAVE_ERROR", "잠시 뒤 실패한 줄만 다시 처리해 주세요. 계속 실패하면 문의해 주세요."));

  private ImportFailureDescriber() {}

  public static List<Issue> describe(ImportTargetType type, String stored) {
    List<Issue> issues = new ArrayList<>();
    if (stored == null || stored.isBlank()) {
      return issues;
    }
    for (String part : stored.split(" / ")) {
      Matcher matcher = ISSUE.matcher(part.strip());
      if (!matcher.matches()) {
        issues.add(new Issue("UNKNOWN", null, null, "처리에 실패했습니다.", generalFix(), false));
        continue;
      }
      String code = matcher.group(1);
      String field = matcher.group(2);
      Optional<ImportTargetField> target =
          field == null ? Optional.empty() : ImportTargetFields.find(type, field);
      String label = target.map(ImportTargetField::label).orElse(null);
      String message = matcher.group(3);
      String fix = FIX.get(code);
      if (fix == null) {
        fix = generalFix();
      } else if (code.equals("REQUIRED_VALUE_MISSING") && label != null) {
        fix = "'" + label + "' " + fix;
      }
      issues.add(
          new Issue(
              code,
              target.map(ImportTargetField::field).orElse(null),
              label,
              message,
              fix,
              target.isPresent()));
    }
    return issues;
  }

  private static String generalFix() {
    return "값을 확인해 고친 뒤 다시 처리해 주세요. 계속 실패하면 문의해 주세요.";
  }
}
