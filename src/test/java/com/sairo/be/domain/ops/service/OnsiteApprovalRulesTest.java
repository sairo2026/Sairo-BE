package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.CheckRequest;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.Checks;
import com.sairo.be.domain.ops.entity.OnsiteTypes;
import com.sairo.be.domain.ops.service.OnsiteApprovalRules.Facts;
import com.sairo.be.global.error.FieldErrorItem;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class OnsiteApprovalRulesTest {

  private static final Instant NOW = Instant.parse("2026-12-21T01:00:00Z");

  private static Facts facts() {
    return new Facts(
        10L,
        7L,
        "서울특별시 종로구",
        "11110-2026-00001",
        "1234567890",
        "김대표",
        "010-1234-5678",
        "테스트공인중개사",
        "서울 종로구 1",
        "김대표",
        "010-1234-5678");
  }

  private static CheckRequest request(
      OnsiteTypes.LookupResult lookup,
      OnsiteTypes.BusinessStatus status,
      Checks checks,
      OffsetDateTime checkedAt,
      String name,
      String phone) {
    return new CheckRequest(
        OnsiteTypes.Decision.PROCEED,
        OnsiteTypes.SourceType.OTHER_OFFICIAL,
        lookup,
        checkedAt,
        status,
        checks,
        name,
        phone,
        "공식 사이트에서 직접 확인",
        "현장에서 신분증과 대표 권한 확인",
        null);
  }

  private static CheckRequest valid() {
    return request(
        OnsiteTypes.LookupResult.MATCHED,
        OnsiteTypes.BusinessStatus.OPERATING,
        new Checks(true, true, true, true),
        NOW.minusSeconds(600).atOffset(ZoneOffset.UTC),
        "김대표",
        "01012345678");
  }

  private static List<String> fields(List<FieldErrorItem> errors) {
    return errors.stream().map(FieldErrorItem::field).toList();
  }

  @Test
  void 모든_조건이_맞으면_진행_위반이_없다() {
    assertThat(OnsiteApprovalRules.proceedViolations(valid(), facts(), NOW)).isEmpty();
  }

  @Test
  void 공식_조회가_일치가_아니면_진행할_수_없다() {
    for (var result :
        List.of(
            OnsiteTypes.LookupResult.MISMATCH,
            OnsiteTypes.LookupResult.NOT_FOUND,
            OnsiteTypes.LookupResult.NOT_REFLECTED,
            OnsiteTypes.LookupResult.UNAVAILABLE)) {
      var errors =
          OnsiteApprovalRules.proceedViolations(
              request(
                  result,
                  OnsiteTypes.BusinessStatus.OPERATING,
                  new Checks(true, true, true, true),
                  NOW.minusSeconds(60).atOffset(ZoneOffset.UTC),
                  "김대표",
                  "010-1234-5678"),
              facts(),
              NOW);
      assertThat(fields(errors)).contains("officialLookupResult");
    }
  }

  @Test
  void 영업_중이_아니면_진행할_수_없다() {
    for (var status :
        List.of(
            OnsiteTypes.BusinessStatus.SUSPENDED,
            OnsiteTypes.BusinessStatus.CLOSED,
            OnsiteTypes.BusinessStatus.UNKNOWN)) {
      var errors =
          OnsiteApprovalRules.proceedViolations(
              request(
                  OnsiteTypes.LookupResult.MATCHED,
                  status,
                  new Checks(true, true, true, true),
                  NOW.minusSeconds(60).atOffset(ZoneOffset.UTC),
                  "김대표",
                  "010-1234-5678"),
              facts(),
              NOW);
      assertThat(fields(errors)).contains("businessStatus");
    }
  }

  @Test
  void 공식_조회가_성공해도_대표_권한과_본인_확인이_없으면_진행할_수_없다() {
    var errors =
        OnsiteApprovalRules.proceedViolations(
            request(
                OnsiteTypes.LookupResult.MATCHED,
                OnsiteTypes.BusinessStatus.OPERATING,
                new Checks(true, true, false, false),
                NOW.minusSeconds(60).atOffset(ZoneOffset.UTC),
                "김대표",
                "010-1234-5678"),
            facts(),
            NOW);

    assertThat(fields(errors))
        .containsExactlyInAnyOrder(
            "checks.representativeAuthorityVerified", "checks.identityVerified");
  }

  @Test
  void 네_항목_중_하나라도_빠지면_각각_위반으로_나온다() {
    var errors =
        OnsiteApprovalRules.proceedViolations(
            request(
                OnsiteTypes.LookupResult.MATCHED,
                OnsiteTypes.BusinessStatus.OPERATING,
                new Checks(false, false, false, false),
                NOW.minusSeconds(60).atOffset(ZoneOffset.UTC),
                "김대표",
                "010-1234-5678"),
            facts(),
            NOW);

    assertThat(fields(errors))
        .containsExactlyInAnyOrder(
            "checks.licenseNumberVerified",
            "checks.businessStatusVerified",
            "checks.representativeAuthorityVerified",
            "checks.identityVerified");
  }

  @Test
  void 공식_자료_확인_시각이_너무_오래됐거나_미래면_진행할_수_없다() {
    for (var checkedAt : List.of(NOW.minusSeconds(25 * 3600), NOW.plusSeconds(3600))) {
      var errors =
          OnsiteApprovalRules.proceedViolations(
              request(
                  OnsiteTypes.LookupResult.MATCHED,
                  OnsiteTypes.BusinessStatus.OPERATING,
                  new Checks(true, true, true, true),
                  checkedAt.atOffset(ZoneOffset.UTC),
                  "김대표",
                  "010-1234-5678"),
              facts(),
              NOW);
      assertThat(fields(errors)).contains("officialCheckedAt");
    }
  }

  @Test
  void 대면_확인한_이름과_연락처가_신청서_또는_계정과_다르면_진행할_수_없다() {
    var otherName =
        OnsiteApprovalRules.proceedViolations(
            request(
                OnsiteTypes.LookupResult.MATCHED,
                OnsiteTypes.BusinessStatus.OPERATING,
                new Checks(true, true, true, true),
                NOW.minusSeconds(60).atOffset(ZoneOffset.UTC),
                "박다른",
                "010-1234-5678"),
            facts(),
            NOW);
    var otherPhone =
        OnsiteApprovalRules.proceedViolations(
            request(
                OnsiteTypes.LookupResult.MATCHED,
                OnsiteTypes.BusinessStatus.OPERATING,
                new Checks(true, true, true, true),
                NOW.minusSeconds(60).atOffset(ZoneOffset.UTC),
                "김대표",
                "010-9999-9999"),
            facts(),
            NOW);
    var accountPhoneMissing =
        OnsiteApprovalRules.proceedViolations(
            valid(),
            new Facts(
                10L,
                7L,
                "서울특별시 종로구",
                "11110-2026-00001",
                "1234567890",
                "김대표",
                "010-1234-5678",
                "테스트공인중개사",
                "서울 종로구 1",
                "김대표",
                null),
            NOW);
    var blankInput =
        OnsiteApprovalRules.proceedViolations(
            request(
                OnsiteTypes.LookupResult.MATCHED,
                OnsiteTypes.BusinessStatus.OPERATING,
                new Checks(true, true, true, true),
                NOW.minusSeconds(60).atOffset(ZoneOffset.UTC),
                null,
                null),
            facts(),
            NOW);

    assertThat(fields(otherName)).containsExactly("applicantName");
    assertThat(fields(otherPhone)).containsExactly("applicantPhone");
    assertThat(fields(accountPhoneMissing)).containsExactly("applicantPhone");
    assertThat(fields(blankInput)).containsExactlyInAnyOrder("applicantName", "applicantPhone");
  }

  @Test
  void 이름은_공백과_연락처는_하이픈_차이를_무시하고_비교한다() {
    assertThat(OnsiteApprovalRules.sameName(" 김 대표 ", "김대표")).isTrue();
    assertThat(OnsiteApprovalRules.samePhone("010 1234 5678", "010-1234-5678")).isTrue();
    assertThat(OnsiteApprovalRules.sameName("", "")).isFalse();
    assertThat(OnsiteApprovalRules.samePhone(null, null)).isFalse();
  }

  @Test
  void 신청_사실이_하나라도_바뀌면_요약이_달라진다() {
    String base = OnsiteApprovalRules.factsDigest(facts());

    assertThat(base).hasSize(64).matches("[a-f0-9]{64}");
    assertThat(OnsiteApprovalRules.factsDigest(facts())).isEqualTo(base);
    Facts f = facts();
    assertThat(
            OnsiteApprovalRules.factsDigest(
                new Facts(
                    f.registrationId(),
                    f.applicantUserId(),
                    f.registrationAuthority(),
                    f.realEstateLicenseNumber(),
                    f.businessRegistrationNumber(),
                    f.representativeName(),
                    f.representativePhone(),
                    "다른사무소",
                    f.address(),
                    f.applicantName(),
                    f.applicantPhone())))
        .isNotEqualTo(base);
    assertThat(
            OnsiteApprovalRules.factsDigest(
                new Facts(
                    f.registrationId(),
                    f.applicantUserId(),
                    f.registrationAuthority(),
                    f.realEstateLicenseNumber(),
                    f.businessRegistrationNumber(),
                    f.representativeName(),
                    "010-0000-0000",
                    f.officeName(),
                    f.address(),
                    f.applicantName(),
                    f.applicantPhone())))
        .isNotEqualTo(base);
  }

  @Test
  void 승인은_기록_뒤_72시간_안에서만_열려_있다() {
    Instant recordedAt = NOW;

    assertThat(OnsiteApprovalRules.approvalWindowOpen(recordedAt, NOW)).isTrue();
    assertThat(OnsiteApprovalRules.approvalWindowOpen(recordedAt, NOW.plusSeconds(72 * 3600)))
        .isTrue();
    assertThat(OnsiteApprovalRules.approvalWindowOpen(recordedAt, NOW.plusSeconds(72 * 3600 + 1)))
        .isFalse();
    assertThat(OnsiteApprovalRules.approvalWindowOpen(recordedAt, NOW.minusSeconds(1))).isFalse();
  }

  @Test
  void 주민등록번호나_긴_숫자열이_든_문구는_거른다() {
    assertThat(OnsiteApprovalRules.leaksSensitiveData("900101-1234567")).isTrue();
    assertThat(OnsiteApprovalRules.leaksSensitiveData("계좌 110-123-456789")).isTrue();
    assertThat(OnsiteApprovalRules.leaksSensitiveData("공식 사이트에서 2026-12-21 확인")).isFalse();
    assertThat(OnsiteApprovalRules.leaksSensitiveData("계좌 1234 5678 9012")).isTrue();
    assertThat(OnsiteApprovalRules.leaksSensitiveData("번호 900101 1234567")).isTrue();
    assertThat(OnsiteApprovalRules.leaksSensitiveData("공식 사이트에서 2026-12-21 14:30 확인")).isFalse();
    assertThat(OnsiteApprovalRules.leaksSensitiveData("신분증 대조 완료")).isFalse();
    assertThat(OnsiteApprovalRules.leaksSensitiveData(null)).isFalse();
  }
}
