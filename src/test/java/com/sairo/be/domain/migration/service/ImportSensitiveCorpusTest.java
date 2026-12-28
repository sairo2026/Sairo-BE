package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ImportSensitiveCorpusTest {

  private record Case(String header, String value, boolean blocked) {}

  private static final List<Case> CASES =
      List.of(
          new Case("비고", "급매, 주차 가능", false),
          new Case("비고", "공동현관 비번 1234", true),
          new Case("비고", "공동현관 비밀번호: abcd!", true),
          new Case("비고", "도어락 설치 완료", false),
          new Case("비고", "첫 줄\n입금 안내: 110 12 345678", true),
          new Case("비고", "수리 필요, 비밀번호 변경 필요", false),
          new Case("도어락 설치 여부", "설치", false),
          new Case("도어락 번호", "1234", true),
          new Case("공동현관 비번", "1234", true),
          new Case("계좌이체 여부", "예", false),
          new Case("계좌번호 확인 여부", "예", false),
          new Case("계좌번호 확인 여부", "아니오", false),
          new Case("계좌번호 확인 여부", "110-123-456789", true),
          new Case("현관 비밀번호 변경 여부", "아니오", false),
          new Case("현관 비밀번호 변경", "qwer1234", true),
          new Case("비밀번호 변경", "qwer1234", true),
          new Case("계좌번호", "110-123-456789", true),
          new Case("환불 계좌", "국민 110-123-456789", true),
          new Case("계좌번호", "", false),
          new Case("주민등록번호", "900101-1234567", true),
          new Case("매매가", "1200000000", false),
          new Case("매매가", "1,200,000,000", false),
          new Case("매매가", "12억", false),
          new Case("매매가", "5억 3천만", false),
          new Case("매매가", "1200000000~1300000000", false),
          new Case("매매가", "9001011230000", true),
          new Case("매매가", "900101-1230000", true),
          new Case("보증금", "1200000000원", false),
          new Case("사업자등록번호", "123-45-67890", false),
          new Case("비고", "사업자등록번호: 123-45-67890", false),
          new Case("사업자등록번호", "900101-1234567", true),
          new Case("연락처", "010-1234-5678", false),
          new Case("메모", "카드키 여부: 예", false),
          new Case("메모", "카드번호: 4111-1111-1111-1111", true),
          new Case("비고", "4111 1111 1111 1111", true),
          new Case("비고", "신용카드 번호 4111111111111111", true),
          new Case("비고", "2026.12.24 계약 예정", false),
          new Case("층수", "3", false),
          new Case("호수", "0000", false),
          new Case("비고", "출입 코드 2580#", true),
          new Case("현관 비밀번호 변경일(YYYY-MM-DD)", "2026-12-24", false),
          new Case("키박스 위치", "101동 경비실", false),
          new Case("비고", "공동현관: 2580#", true),
          new Case("키박스", "2580#", true),
          new Case("키박스 위치", "현관 옆 화분", false),
          new Case("키박스 위치", "현관 옆 화분 (2580#)", true),
          new Case("키박스 위치", "현관 옆 화분 (A12B)", true),
          new Case("키박스 위치", "현관 옆 화분 A12B", true),
          new Case("키박스 위치", "지하 B1층 주차장 옆", false),
          new Case("키박스 위치", "정문 옆 (지하 1층)", false),
          new Case("비고", "공동현관 2580#", true),
          new Case("비고", "현관 2026-12-24 교체", false),
          new Case("비고", "도어락 1개 설치", false),
          new Case("월세 계좌", "110123450000", true),
          new Case("계좌 개설일", "2026-12-24", false),
          new Case("여권상 영문명", "MINJI KIM", false),
          new Case("여권번호", "M12345678", true),
          new Case("입금 계좌 은행명", "국민은행", false),
          new Case("입금 계좌 (은행명)", "국민은행", false),
          new Case("비고", "출입 PIN 2580", true),
          new Case("PIN", "2580", true),
          new Case("비고", "공동현관 암호: A12B", true),
          new Case("비고", "계좌 이체 100000원", false),
          new Case("비고", "카드 100만원 결제", false),
          new Case("암호", "A12B", true),
          new Case("암호 (선택)", "A12B", true),
          new Case("Door Code", "A12B", true),
          new Case("비고", "Door Code:A12B", true),
          new Case("관리 사이트 암호 (관리자용)", "Ab12!xyz", true),
          new Case("주민등록지", "서울시 성북구 정릉로 77", false),
          new Case("도어락 모델명", "SHP-DP740", false),
          new Case("현관 비밀번호 변경일", "2026년 12월 24일", false),
          new Case("사업자등록번호", "123-45-67890", false),
          new Case("관리자 PW", "roomKey!", true),
          new Case("월세 이체 계좌", "국민 123 456 789012 홍길동", true),
          new Case("비고", "사이트 로그인 암호는 roomKey!", true),
          new Case("공동현관 비밀번호 교체 예정일", "2026-12-29", false),
          new Case("비고", "삼성 도어락 SHP-DP740", false),
          new Case("분양가", "1200000000", false),
          new Case("Door Code", "20251224", true),
          new Case("자동문 코드", "2580", true),
          new Case("매물 메모", "도어락 교체 20261225", false),
          new Case("매물 메모", "키박스 열 때 20261225 누르세요", true),
          new Case("매물 메모", "도어락 20261225 입력", true),
          new Case("매물 메모", "도어락 비번 20261225", true),
          new Case("비고", "도어락 배터리 CR 2032 교체", false),
          new Case("기본주소", "서울시 강남구 테헤란로 1 Gate Code: 2580", true),
          new Case("도어락 비밀번호 전달 방식", "A12B", true),
          new Case("고객 비고", "계좌번호(임대인) 110 123 456789", true),
          new Case("고객 비고", "임대인 여권 사본: M12345678", true),
          new Case("현관 번호키 모델", "SHP-DP740", false),
          new Case("도어락", "GATEMAN", false),
          new Case("키박스 위치", "관리사무소 보관 (대표번호 1588-1234)", false),
          new Case("방문 접수번호", "2026-12-24-001", false),
          new Case("비고", "공동현관에서 별표 누른 후 2580번을 누르세요", true),
          new Case("비고", "비밀번호: 미정 (기존 2580#)", true),
          new Case("비고", "계좌번호: 미정 (기존 123 456 789012)", true),
          new Case("비고", "여권번호는 M 12345678", true),
          new Case("비고", "IBK 123 456 789012 (임대인)", true),
          new Case("도어락", "삼성(SAMSUNG)", false),
          new Case("공동현관 출입", "카드키(NFC)", false),
          new Case("공동현관 비밀번호 확인 여부", "확인 완료 (2580)", true),
          new Case("현관 비밀번호 변경일", "2026-12-24 오전 10시", false),
          new Case("비고", "국민은행 2026-12-24 14:30 방문", false),
          new Case("키박스 위치", "경비실 내선 1234", false),
          new Case("비고", "임대인 +82 10-1234-5678", false),
          new Case("매물 비고", "Lockbox code is A-2580", true),
          new Case("비고", "국민은행 예금주 김민수 123456 01 123456", true),
          new Case("외국인등록증상 성명", "김민수", false),
          new Case("도어락", "삼성 SHP-DP740", false),
          new Case("현관 비밀번호 변경일", "2026-12-24 (목) 오전 10:30", false),
          new Case("매물 메모", "도어락 2024년 교체", false),
          new Case("비고", "국민은행 김민수 123456 01 123456", true),
          new Case("매물 비고", "Lockbox code is 2580", true),
          new Case("채권최고액", "1200000000", false),
          new Case("주민등록상 성명", "김민수", false),
          new Case("고객 메모", "보증금 입금 120000000원", false),
          new Case("비고", "국민은행 (임대인) 123456 01 123456", true),
          new Case("매물 비고", "Gate Code:A12B", true),
          new Case("공동현관 비밀번호 안내", "2580번을 누르세요", true),
          new Case("현관 비밀번호 변경일", "2026년 12월 24일 (목) 14:30", false),
          new Case("고객 메모", "월세 입금 통장 123 45 678901 (임대인)", true),
          new Case("현관 비밀번호 변경일", "2026. 12. 24. (목) 14:30", false),
          new Case("고객 메모", "국민 123456 01 123456 홍길동", true),
          new Case("비고", "공동현관에서 별표 누른 후 2580 누르세요", true),
          new Case("도어락 교체일", "교체 완료 (2026-12-24)", false),
          new Case("네이버 매물번호", "2601234567", false),
          new Case("임대인 비상연락처", "+82 10-1234-5678", false),
          new Case("비고", "공동현관 비밀 번호 2580", true),
          new Case("공동현관", "101 동 1층 출입구", false),
          new Case("비고", "비밀번호: 없음 (경비실 호출)", false),
          new Case("보증금/월세", "50000000~60000000 / 1500000", false),
          new Case("월세 입금 통장", "110 123 456789", true),
          new Case("공동현관 비밀번호 변경 여부", "변경 완료 (임대인 확인, 임차인 전달)", false),
          new Case("비고", "방문 시 공동 출입구 코드 2580", true),
          new Case("고객 메모", "국민은행 02-1234-5678", false),
          new Case("고객 메모", "국민은행 2026-12-24 방문", false),
          new Case("비고", "비밀번호: 없음\n경비실 호출", false),
          new Case("공동현관 비밀번호 전달 절차", "SMS 발송", false),
          new Case("Lockbox Code", "2580", true),
          new Case("비고", "국민은행 123456 01 123456", true),
          new Case("고객 메모", "비밀번호: 없음", false),
          new Case("고객 메모", "Passport No. M12345678", true),
          new Case("현관 비밀번호 변경 여부", "미변경 - 임대인 확인 필요", false),
          new Case("도어락 설치일", "2026-12-24 (목)", false),
          new Case("외국인등록증상 현주소", "서울특별시 성북구 정릉로 77", false),
          new Case("키패드 코드", "2580", true),
          new Case("주민등록상 현주소", "서울시 성북구 정릉로 77", false),
          new Case("도어락 설치일", "2026-12-24", false),
          new Case("비고", "공동현관은 1010 동 경비실 옆", false),
          new Case("비고", "Gate Code 2580", true),
          new Case("고객 메모", "Passport Number M12345678", true),
          new Case("키박스 위치", "1010 동 1층 경비실", false),
          new Case("공동현관 비밀번호 안내", "방문 직전 임대인에게 전화", false),
          new Case("매매가", "1200000000", false),
          new Case("인터폰 코드", "2580", true),
          new Case("외국인등록증상 주소", "서울특별시 강남구 테헤란로 1", false),
          new Case("공동현관 비밀번호 변경일", "미정 (임대인 확인 중)", false),
          new Case("비고", "대문 코드 2580", true),
          new Case("도어락 비밀번호 전달 방법", "방문 직전 임대인에게 전화", false),
          new Case("공동현관 비밀번호 교체 예정일", "2026. 12. 29.", false),
          new Case("비고", "자동문 코드 4826#", true),
          new Case("공동현관 비밀번호 변경일", "2026년 12월 24일 오후 2시", false),
          new Case("공동현관 비밀번호 변경일", "2026년 12월 24일 오후 2시 30분", false),
          new Case("Gate Code", "2580", true),
          new Case("키박스 위치", "지하주차장 (B101) 기둥 옆", false),
          new Case("도어락 배터리 규격", "AAA 4개", false),
          new Case("보증금/월세", "1200000000 / 1000000", false),
          new Case("여권 ID", "M23456789", true),
          new Case("비고", "카드 결제 50000", false),
          new Case("실거래가", "1200000000", false),
          new Case("현관 비밀번호 변경일", "2026년 12월 24일 14:30", false),
          new Case("키박스 위치", "현관 옆 화분 (코드 258)", true),
          new Case("도어락 모델명", "SHS1321", false),
          new Case("현관 비밀번호 변경일", "20261224", false),
          new Case("매물 메모", "매매가 1250000000원", false),
          new Case("Access Code", "2580", true),
          new Case("키박스 위치", "지하주차장 B101 기둥 옆", false),
          new Case("키박스 위치", "현관 옆 화분 A12B", true),
          new Case("Passport ID", "M12345678", true),
          new Case("키박스 위치", "지하주차장 B12 기둥 옆", false),
          new Case("비고", "카드 결제 100,000원", false),
          new Case("핀 번호", "2580", true),
          new Case("Resident Address", "서울시 성북구 정릉로 77", false),
          new Case("Resident Registration No", "900101-1234567", true),
          new Case("키박스 위치", "현관 옆 화분 (A12B)", true),
          new Case("Passport #", "M12345678", true),
          new Case("여권 (2)", "M12345678", true),
          new Case("주민등록상 거주지", "서울시 성북구 정릉로 77", false),
          new Case("희망가", "1287654320원", false),
          new Case("비고", "pinned 메모 2026", false),
          new Case("비고", "월세 계좌 국민 1234 56 789012", true),
          new Case("잔금", "4222222222222", true),
          new Case("주민등록상 주소", "서울시 성북구 정릉로 77", false),
          new Case("비고", "카드 결제 완료 123", false),
          new Case("비고", "공동현관 1010동 경비실 옆", false),
          new Case("입금 계좌 별칭", "보증금 수납용", false),
          new Case("입금 계좌", "국민 1234 56 789012", true),
          new Case("월세 계좌", "국민 1234 56 789012", true),
          new Case("비고", "4000000000000000006", true),
          new Case("비고", "공동현관 101동 경비실 옆", false),
          new Case("계좌 이체 금액", "1200000000", false),
          new Case("비고", "여권번호 M12345678", true),
          new Case("비고", "공동현관 A12B", true),
          new Case("비고", "카드번호 4000000000000000006", true),
          new Case("비고", "계좌 이체 완료", false),
          new Case("비고", "카드 결제 2회", false),
          new Case("비고", "출입문 3중 잠금", false),
          new Case("비고", "계좌 110-123-456789", true),
          new Case("키박스 위치", "101동 1502호 앞", false),
          new Case("키박스 위치", "2026-12-24 설치", false),
          new Case("현관 비밀번호 변경일(YYYY-MM-DD)", "2026-12-24 14:30", false),
          new Case("현관 비밀번호 변경일", "2026-12-24T14:30:05", false),
          new Case("월세 계좌", "110123450000", true),
          new Case("공동현관", "2580#", true),
          new Case("공동현관", "1층 우편함 옆", false),
          new Case("도어락", "비번 설정함", false),
          new Case("계좌번호 확인일", "2026-12-20", false),
          new Case("계좌번호 확인일", "110-123-456789", true),
          new Case("비고", "잔금: 1287654320원\n비고: 잔금일 조율 중", false),
          new Case("잔금", "1287654320원", false),
          new Case("잔금", "1287654320", false),
          new Case("연락처", "0507 1234 5678", false),
          new Case("연락처", "0507-1234-5678", false),
          new Case("계좌번호 확인 여부 (2)", "예", false),
          new Case("계좌번호 확인 여부 (2)", "110-123-456789", true),
          new Case("잔금", "입금계좌 110123450000", true),
          new Case("비고", "공동현관 비번은 1234", true),
          new Case("비고", "도어락 비밀번호는 abcd12", true),
          new Case("현관 비밀번호 변경 여부", "1234", true),
          new Case("계좌번호 확인 여부", "1", false),
          new Case("계좌번호 확인 여부", "0", false),
          new Case("신용카드 결제 수수료", "3,000원", false),
          new Case("신용카드", "4111-1111-1111-1111", true),
          new Case("체크카드 사용 여부", "예", false),
          new Case("사업자등록번호", "110-12-34567", false),
          new Case("사업자등록번호", "110-123-456789", true),
          new Case("매매가", "12억 3천만", false),
          new Case("매매가", "12억~13억", false));

  @Test
  void 현실적인_입력_표에서_막을_값만_막는다() {
    List<String> wrong = new ArrayList<>();
    for (Case c : CASES) {
      boolean actual = ImportSensitiveColumns.blocksExtra(c.header(), c.value());
      if (actual != c.blocked()) {
        wrong.add(c.header() + " | " + c.value() + " | 기대=" + c.blocked() + " 실제=" + actual);
      }
    }
    assertThat(wrong).isEmpty();
  }

  @Test
  void 원본_ID에는_카드와_계좌_형식도_막고_업무_번호는_통과시킨다() {
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("customerSourceId", "4111-1111-1111-1111"))
        .isTrue();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("customerSourceId", "110-123-456789"))
        .isTrue();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("customerSourceId", "4111111111111111"))
        .isTrue();
    assertThat(ImportSensitiveColumns.mergedTextHoldsSecret("비고: 급매\n키박스 위치: 현관 옆 화분 A12B"))
        .isTrue();
    assertThat(ImportSensitiveColumns.mergedTextHoldsSecret("비고: 급매\n주차: 가능")).isFalse();
    assertThat(ImportSensitiveColumns.mergedTextHoldsSecret("키박스 위치: 미정 (위치 확인 중)\n  2580#"))
        .isTrue();
    assertThat(ImportSensitiveColumns.groupAmount("매매가", "1200000000 (협의)"))
        .isEqualTo("1,200,000,000 (협의)");
    assertThat(ImportSensitiveColumns.mergedTextHoldsSecret("키박스 위치: 1층 화분 옆\n  번호: 258")).isTrue();
    assertThat(ImportSensitiveColumns.groupAmount("보증금/월세", "5000000000~6000000000 / 1500000"))
        .isEqualTo("5,000,000,000~6,000,000,000 / 1500000");
    assertThat(ImportSensitiveColumns.mergedTextHoldsSecret("비밀번호: 없음\n경비실 호출")).isFalse();
    assertThat(ImportSensitiveColumns.mergedTextHoldsSecret("키박스 위치: 현관 옆 화분\n2580#")).isTrue();
    assertThat(ImportSensitiveColumns.mergedTextHoldsSecret("비고: 110-123-456789\n특이사항: 임대인 확인"))
        .isTrue();
    assertThat(ImportSensitiveColumns.isMergedColumn(ImportSensitiveColumns.MERGED_COLUMNS))
        .isTrue();
    assertThat(
            ImportSensitiveColumns.looksLikeSecretFor(
                "customerSourceId", "CRM-4000000000000000006"))
        .isTrue();
    assertThat(
            ImportSensitiveColumns.looksLikeSecretFor(
                "maintenanceFeeAmount", "4111 1111 1111 1111"))
        .isTrue();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("customerSourceId", "1234567890123456"))
        .isFalse();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("customerSourceId", "900101-1234567"))
        .isTrue();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "A-1024")).isFalse();
    assertThat(ImportSensitiveColumns.holdsStrayNumber("110-123-456789")).isTrue();
    assertThat(ImportSensitiveColumns.holdsStrayNumber("010-1234-5678")).isFalse();
    assertThat(ImportSensitiveColumns.holdsStrayNumber("123-45-67890")).isFalse();
    assertThat(ImportSensitiveColumns.holdsStrayNumber("2026-12-24")).isFalse();
    assertThat(ImportSensitiveColumns.isPrefixedBusinessId("CRM-20261224-10007")).isTrue();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "CRM-20261224-001"))
        .isFalse();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "CRM-2026122400001"))
        .isFalse();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "CRM-9001011234567"))
        .isTrue();
    assertThat(ImportSensitiveColumns.groupAmount("보증금/월세", "1200000000 / 1000000"))
        .isEqualTo("1,200,000,000 / 1000000");
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "2026-0012"))
        .isFalse();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "12345")).isFalse();
    assertThat(ImportSensitiveColumns.holdsStrayNumber("2026-12-24-001")).isFalse();
    assertThat(
            ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "Lockbox code is 2580"))
        .isTrue();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "2026-12-24-001"))
        .isFalse();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "202612240001"))
        .isFalse();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("propertySourceId", "20261224-001"))
        .isFalse();
    assertThat(ImportSensitiveColumns.looksLikeSecretFor("customerSourceId", "비밀번호: abcd"))
        .isTrue();
  }

  @Test
  void 고객_저장_검사도_이름표가_붙은_사업자번호만_계좌로_보지_않는다() {
    assertThat(
            com.sairo.be.domain.customer.service.SensitiveDataDetector.detect(
                "사업자등록번호: 123-45-67890"))
        .isFalse();
    assertThat(com.sairo.be.domain.customer.service.SensitiveDataDetector.detect("계좌 123-45-67890"))
        .isTrue();
    assertThat(
            com.sairo.be.domain.customer.service.SensitiveDataDetector.detect(
                "사업자등록번호: 123-45-67890\n계좌 110-123-456789"))
        .isTrue();
  }

  @Test
  void 한_줄_검사를_합쳐도_표지와_열별_예외를_포함한_기존_두_검사의_합과_같다() {
    var samples = new ArrayList<>(CASES);
    samples.addAll(
        List.of(
            new Case("고객명", "가상고객 1572", false),
            new Case("연락처", "000-5000-0123", false),
            new Case("금액", "1000000000", false),
            new Case("사업자 번호", "123-45-67890", false),
            new Case("메모", "비고: 첫 줄\n  출입 비번 4567", true),
            new Case("메모", "첫 줄\r\n비고: 비밀번호 1234", true),
            new Case("메모", "010.1234.5678", false),
            new Case("거래처 ID", " 12345678901 ", false)));
    for (Case sample : samples) {
      String grouped = ImportSensitiveColumns.groupAmount(sample.header(), sample.value());
      boolean expected =
          ImportSensitiveColumns.looksSensitiveText(sample.header(), grouped)
              || ImportSensitiveColumns.mergedTextHoldsSecret(sample.value());
      assertThat(ImportSensitiveColumns.cellHoldsSecret(sample.header(), grouped, sample.value()))
          .as("열 %s", sample.header())
          .isEqualTo(expected);
    }
  }

  @Test
  void 같은_제목의_다른_셀은_민감정보와_금액을_각각_다시_판정한다() {
    var headers = new ImportSensitiveColumns.PreviewHeaders();
    var samples = new ArrayList<>(CASES);
    samples.addAll(
        List.of(
            new Case("연락처", "000-5000-0123", false),
            new Case("고객번호", "BURST-1-32", false),
            new Case("금액", "1000000000 (원)", false),
            new Case("금액", "1000000000 ~ 2000000000", false)));
    for (Case sample : samples) {
      String column = sample.header();
      for (String value : List.of("없음", sample.value(), "출입 비번 4567", "")) {
        assertThat(ImportSensitiveColumns.headerHoldsCode(column, value, headers))
            .as("열 %s", column)
            .isEqualTo(ImportSensitiveColumns.headerHoldsCode(column, value));
        assertThat(ImportSensitiveColumns.groupAmount(column, value, headers))
            .as("열 %s", column)
            .isEqualTo(ImportSensitiveColumns.groupAmount(column, value));
      }
    }
  }
}
