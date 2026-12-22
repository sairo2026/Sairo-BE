package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.office.entity.OfficeRegistration;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.CheckRequest;
import com.sairo.be.domain.ops.entity.OnsiteTypes;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.ApplicantRow;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.DesignationRow;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

final class OnsiteApprovalRules {

  static final Duration CHECK_VALIDITY = Duration.ofHours(72);
  static final Duration OFFICIAL_CHECK_MAX_AGE = Duration.ofHours(24);
  static final Duration CLOCK_SKEW = Duration.ofMinutes(5);
  static final Duration DESIGNATION_VALIDITY = Duration.ofDays(30);

  private static final Pattern RESIDENT_NUMBER =
      Pattern.compile("(?<!\\d)\\d{6}[- ]?[1-8]\\d{6}(?!\\d)");
  private static final Pattern LONG_DIGIT_RUN =
      Pattern.compile("(?<!\\d)\\d(?:[\\d-]{8,22})\\d(?!\\d)");
  private static final Pattern SPACED_DIGIT_RUN =
      Pattern.compile("(?<!\\d)\\d(?:[\\d ]{8,22})\\d(?!\\d)");
  private static final int LONG_DIGIT_RUN_MIN_DIGITS = 10;

  private OnsiteApprovalRules() {}

  record Facts(
      long registrationId,
      long applicantUserId,
      String registrationAuthority,
      String realEstateLicenseNumber,
      String businessRegistrationNumber,
      String representativeName,
      String representativePhone,
      String officeName,
      String address,
      String applicantName,
      String applicantPhone) {}

  static Facts facts(OfficeRegistration registration, ApplicantRow applicant) {
    return new Facts(
        registration.getId(),
        registration.getApplicantUserId(),
        registration.getRegistrationAuthority(),
        registration.getRealEstateLicenseNumber(),
        registration.getBusinessRegistrationNumber(),
        registration.getRequestedRepresentativeName(),
        registration.getRequestedRepresentativePhone(),
        registration.getRequestedOfficeName(),
        registration.getRequestedAddress(),
        applicant.name(),
        applicant.phone());
  }

  static String factsDigest(Facts facts) {
    StringBuilder canonical = new StringBuilder();
    for (String part :
        List.of(
            Long.toString(facts.registrationId()),
            Long.toString(facts.applicantUserId()),
            nullToEmpty(facts.registrationAuthority()),
            nullToEmpty(facts.realEstateLicenseNumber()),
            nullToEmpty(facts.businessRegistrationNumber()),
            nullToEmpty(facts.representativeName()),
            digits(facts.representativePhone()),
            nullToEmpty(facts.officeName()),
            nullToEmpty(facts.address()),
            nullToEmpty(facts.applicantName()),
            digits(facts.applicantPhone()))) {
      canonical.append(part.length()).append(':').append(part).append(';');
    }
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256")
              .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", e);
    }
  }

  static boolean designationMatches(DesignationRow designation, Facts facts) {
    return designation.registrationAuthority().equals(facts.registrationAuthority())
        && designation.realEstateLicenseNumber().equals(facts.realEstateLicenseNumber())
        && designation.businessRegistrationNumber().equals(facts.businessRegistrationNumber());
  }

  static boolean designationMatches(DesignationRow designation, OfficeRegistration registration) {
    return designation.registrationAuthority().equals(registration.getRegistrationAuthority())
        && designation.realEstateLicenseNumber().equals(registration.getRealEstateLicenseNumber())
        && designation
            .businessRegistrationNumber()
            .equals(registration.getBusinessRegistrationNumber());
  }

  static boolean approvalWindowOpen(Instant recordedAt, Instant now) {
    return !now.isBefore(recordedAt) && !now.isAfter(recordedAt.plus(CHECK_VALIDITY));
  }

  static List<FieldErrorItem> textViolations(CheckRequest request) {
    List<FieldErrorItem> errors = new ArrayList<>();
    addTextViolation(errors, "officialSourceNote", request.officialSourceNote());
    addTextViolation(errors, "fieldCheckNote", request.fieldCheckNote());
    addTextViolation(errors, "memo", request.memo());
    return errors;
  }

  static List<FieldErrorItem> textViolations(String officialSourceNote, String memo) {
    List<FieldErrorItem> errors = new ArrayList<>();
    addTextViolation(errors, "officialSourceNote", officialSourceNote);
    addTextViolation(errors, "memo", memo);
    return errors;
  }

  static boolean leaksSensitiveData(String text) {
    if (text == null || text.isEmpty()) {
      return false;
    }
    if (RESIDENT_NUMBER.matcher(text).find()) {
      return true;
    }
    for (Pattern pattern : new Pattern[] {LONG_DIGIT_RUN, SPACED_DIGIT_RUN}) {
      var matcher = pattern.matcher(text);
      while (matcher.find()) {
        if (matcher.group().replaceAll("[ -]", "").length() >= LONG_DIGIT_RUN_MIN_DIGITS) {
          return true;
        }
      }
    }
    return false;
  }

  static List<FieldErrorItem> proceedViolations(CheckRequest request, Facts facts, Instant now) {
    List<FieldErrorItem> errors = new ArrayList<>();
    if (!request.checks().licenseNumberVerified()) {
      errors.add(invalid("checks.licenseNumberVerified", "개설등록번호를 확인해야 합니다."));
    }
    if (!request.checks().businessStatusVerified()) {
      errors.add(invalid("checks.businessStatusVerified", "사업자 영업 상태를 확인해야 합니다."));
    }
    if (!request.checks().representativeAuthorityVerified()) {
      errors.add(invalid("checks.representativeAuthorityVerified", "신청자의 실제 대표 권한을 직접 확인해야 합니다."));
    }
    if (!request.checks().identityVerified()) {
      errors.add(invalid("checks.identityVerified", "신청자 본인을 확인해야 합니다."));
    }
    if (request.officialLookupResult() != OnsiteTypes.LookupResult.MATCHED) {
      errors.add(invalid("officialLookupResult", "공식 자료에서 일치하는 결과가 확인된 경우에만 진행할 수 있습니다."));
    }
    if (request.businessStatus() != OnsiteTypes.BusinessStatus.OPERATING) {
      errors.add(invalid("businessStatus", "영업 중인 사업자만 진행할 수 있습니다."));
    }
    Instant checkedAt = request.officialCheckedAt().toInstant();
    if (checkedAt.isAfter(now.plus(CLOCK_SKEW))
        || checkedAt.isBefore(now.minus(OFFICIAL_CHECK_MAX_AGE))) {
      errors.add(invalid("officialCheckedAt", "공식 자료는 최근 24시간 안에 확인한 것이어야 합니다."));
    }
    if (!sameName(request.applicantName(), facts.representativeName())
        || !sameName(request.applicantName(), facts.applicantName())) {
      errors.add(invalid("applicantName", "대면 확인한 이름이 신청서 대표자명 및 신청자 계정과 일치해야 합니다."));
    }
    if (!samePhone(request.applicantPhone(), facts.representativePhone())
        || !samePhone(request.applicantPhone(), facts.applicantPhone())) {
      errors.add(invalid("applicantPhone", "대면 확인한 연락처가 신청서 연락처 및 신청자 계정과 일치해야 합니다."));
    }
    return errors;
  }

  static boolean sameName(String input, String expected) {
    String left = compactName(input);
    return !left.isEmpty() && left.equals(compactName(expected));
  }

  static boolean samePhone(String input, String expected) {
    String left = digits(input);
    return !left.isEmpty() && left.equals(digits(expected));
  }

  static String digits(String value) {
    return value == null ? "" : value.replaceAll("[^0-9]", "");
  }

  private static String compactName(String value) {
    return value == null
        ? ""
        : Normalizer.normalize(value, Normalizer.Form.NFC).replaceAll("\\s+", "");
  }

  private static String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  private static void addTextViolation(List<FieldErrorItem> errors, String field, String text) {
    if (leaksSensitiveData(text)) {
      errors.add(
          new FieldErrorItem(
              field, FieldErrorCode.NOT_ALLOWED, "주민등록번호나 계좌번호처럼 보이는 숫자는 적을 수 없습니다."));
    }
  }

  private static FieldErrorItem invalid(String field, String message) {
    return new FieldErrorItem(field, FieldErrorCode.INVALID_VALUE, message);
  }
}
