package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.customer.service.SensitiveDataDetector;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ImportSecretLabelScanTest {

  private static final List<String> PARTS =
      List.of(
          "비밀",
          "비밀 번호",
          "비번",
          "암호",
          "암호화폐",
          "passport",
          "여권",
          "pw",
          "도어락",
          "현관",
          "공동 현관",
          "출입",
          "출입구",
          "대문",
          "게이트",
          "GATE",
          "인터폰",
          "InterCom",
          "키패드",
          "KeyPad",
          "Lock Box",
          "자동문",
          "키 박스",
          "열쇠",
          "패스워드",
          "Password",
          "passwd",
          "CVC",
          "cvv",
          "OTP",
          "Pin",
          "Door Code",
          "access code",
          "Entry Code",
          "pass code",
          "KEY BOX",
          "카드",
          "계좌",
          "주민",
          "은행",
          "국민",
          "통장",
          "KB",
          "번호",
          "코드",
          "code",
          "는",
          ": ",
          ":",
          "=",
          "없음",
          "1234",
          "12345#",
          "20261229",
          "2026-12-29",
          "900101-1234567",
          "010-1234-5678",
          "110-123-456789",
          "4111 1111 1111 1111",
          "가상고객",
          "가상로 12번지",
          "101동 1203호",
          "BURST-0-12",
          "MIXED-IMP-77",
          "a@b.co",
          "M12345678",
          " ",
          "\n",
          "-",
          "ab1");

  @ParameterizedTest
  @ValueSource(
      strings = {
        "비밀번호: abcd",
        "비번 1234",
        "암호 : abcd",
        "passport: M1",
        "여권번호 M12345678",
        "PW: abcd",
        "도어락 비번 1234",
        "현관 1234",
        "출입 코드: 1234",
        "대문 12345",
        "게이트 1234#",
        "Gate code 1234",
        "인터폰 1234",
        "INTERCOM 1234",
        "키패드 1234",
        "keypad 1234",
        "lock box 1234",
        "자동문 1234",
        "키 박스 1234",
        "열쇠 1234",
        "패스워드 abcd1",
        "Password = abcd",
        "passwd = abcd",
        "cvc 123",
        "CVV 123",
        "otp 123456",
        "pin 1234",
        "Door Code 1234",
        "access code 12a4",
        "entry code 12a4",
        "pass code 1234",
        "key box 1234",
        "카드 번호 1234",
        "계좌 1234567",
        "주민 1234567",
        "국민 110-123-456789"
      })
  void 표지마다_앞선_확인이_패턴_검사를_막지_않는다(String text) {
    assertThat(ImportSensitiveColumns.labeledSecretMatches(text)).isTrue();
    assertThat(ImportSensitiveColumns.holdsLabeledSecret(text)).isTrue();
  }

  @Test
  void 섞은_문장에서도_앞선_확인을_거친_판정이_전체_패턴_판정과_같다() {
    Random random = new Random(20261229L);
    int detected = 0;
    for (int round = 0; round < 40_000; round++) {
      String text = sentence(random);
      boolean expected = ImportSensitiveColumns.labeledSecretMatches(text);
      detected += expected ? 1 : 0;
      assertThat(ImportSensitiveColumns.holdsLabeledSecret(text)).as(text).isEqualTo(expected);
    }
    assertThat(detected).isBetween(4_000, 36_000);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"010-1234-5678", "01012345678", "02-123-4567", "0212345678", "000-5000-0001"})
  void 국내_전화번호는_열_이름과_관계없이_민감_번호가_아니다(String phone) {
    assertThat(SensitiveDataDetector.isDomesticPhone(phone)).isTrue();
    assertThat(SensitiveDataDetector.detect(phone)).isFalse();
    for (String column : new String[] {null, "연락처", "금액", "매물번호", "사업자번호"}) {
      assertThat(ImportSensitiveColumns.looksSensitive(column, phone)).isFalse();
    }
  }

  @Test
  void 열_판정을_재사용해도_열마다_판정한_결과와_같다() {
    Random random = new Random(20261229L);
    ImportSensitiveColumns.PreviewHeaders headers = new ImportSensitiveColumns.PreviewHeaders();
    String[] columns = {
      "성명", "비밀번호", "현관 비밀번호", "계좌번호", "통장 잔액", "주민번호 확인일", "출입 방법", "열쇠 위치", "비번 변경일", null
    };
    for (int round = 0; round < 10_000; round++) {
      String text = sentence(random);
      String column = columns[random.nextInt(columns.length)];
      assertThat(ImportSensitiveColumns.headerHoldsCode(column, text, headers))
          .as(column + " " + text)
          .isEqualTo(ImportSensitiveColumns.headerHoldsCode(column, text));
      assertThat(ImportSensitiveColumns.statusHoldsValue(column, text, headers))
          .as(column + " " + text)
          .isEqualTo(ImportSensitiveColumns.statusHoldsValue(column, text));
    }
  }

  private static String sentence(Random random) {
    StringBuilder text = new StringBuilder();
    for (int i = 1 + random.nextInt(5); i > 0; i--) {
      text.append(PARTS.get(random.nextInt(PARTS.size())));
      if (random.nextInt(3) == 0) {
        text.append(' ');
      }
    }
    return text.toString();
  }
}
