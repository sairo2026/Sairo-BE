package com.sairo.be.domain.support.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.PhoneNumbers;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

public final class EnterpriseLeadParser {

  public static final int COUNT_MAX = 100_000;
  static final String ACK_VERSION = "acknowledgedNoticeVersion";
  static final String ACK_HASH = "acknowledgedNoticeHash";
  private static final String ACK_QUOTE_VERSION = "acknowledgedQuoteVersion";
  private static final String ACK_QUOTE_HASH = "acknowledgedQuoteTermsHash";
  private static final String CONFIRMED = "confirmed";
  private static final String REFUND_ACKNOWLEDGED = "refundTermsAcknowledged";
  private static final Set<String> QUOTE_ACCEPTANCE_KEYS =
      Set.of(ACK_QUOTE_VERSION, ACK_QUOTE_HASH, CONFIRMED, REFUND_ACKNOWLEDGED);
  private static final Pattern SHA_256_HEX = Pattern.compile("[0-9a-f]{64}");

  private static final Set<String> KEYS =
      Set.of(
          "companyName",
          "contactName",
          "contactEmail",
          "contactPhone",
          "branchCount",
          "expectedSeats",
          "migrationNeeded",
          "content",
          ACK_VERSION,
          ACK_HASH);
  private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s.]+(\\.[^@\\s.]+)+$");
  private static final Pattern PHONE = Pattern.compile("^[0-9+()\\- ]{7,30}$");

  public record LeadInput(
      String companyName,
      String contactName,
      String contactEmail,
      String contactPhone,
      int branchCount,
      int expectedSeats,
      boolean migrationNeeded,
      String content) {}

  private EnterpriseLeadParser() {}

  public static LeadInput parse(JsonNode body) {
    CustomerInput.requireObject(body, KEYS);
    String companyName = CustomerInput.requiredText(body, "companyName", 200, false);
    String contactName = CustomerInput.requiredText(body, "contactName", 50, false);
    String contactEmail = CustomerInput.requiredText(body, "contactEmail", 254, false);
    if (!EMAIL.matcher(contactEmail).matches()) {
      throw CustomerInput.invalid("contactEmail", FieldErrorCode.INVALID_FORMAT, "이메일 형식이 아닙니다.");
    }
    String contactPhone = CustomerInput.requiredText(body, "contactPhone", 30, false);
    if (!PhoneNumbers.isContactNumber(contactPhone)) {
      throw CustomerInput.invalid("contactPhone", FieldErrorCode.INVALID_FORMAT, "연락처 형식이 아닙니다.");
    }
    int branchCount = count(body, "branchCount");
    int expectedSeats = count(body, "expectedSeats");
    boolean migrationNeeded = CustomerInput.requiredBoolean(body, "migrationNeeded");
    String content = CustomerInput.requiredText(body, "content", InputRules.BODY_MEMO_MAX, false);
    requiredAcknowledgement(body);
    return new LeadInput(
        companyName,
        contactName,
        contactEmail,
        contactPhone,
        branchCount,
        expectedSeats,
        migrationNeeded,
        content);
  }

  public record Acknowledgement(String version, String hash) {}

  public static Acknowledgement requiredAcknowledgement(JsonNode body) {
    return new Acknowledgement(
        CustomerInput.requiredText(body, ACK_VERSION, 20, false),
        CustomerInput.requiredText(body, ACK_HASH, 64, false));
  }

  record QuoteAcknowledgement(int version, String hash) {}

  static QuoteAcknowledgement requireQuoteAcknowledgement(JsonNode body) {
    CustomerInput.requireObject(body, QUOTE_ACCEPTANCE_KEYS);
    long version = CustomerInput.requiredLong(body, ACK_QUOTE_VERSION);
    if (version < 1 || version > Integer.MAX_VALUE) {
      throw CustomerInput.invalid(
          ACK_QUOTE_VERSION, FieldErrorCode.OUT_OF_RANGE, "양의 견적 버전이 필요합니다.");
    }
    String hash = CustomerInput.requiredText(body, ACK_QUOTE_HASH, 64, false);
    if (!SHA_256_HEX.matcher(hash).matches() || !hash.equals(body.get(ACK_QUOTE_HASH).asString())) {
      throw CustomerInput.invalid(
          ACK_QUOTE_HASH, FieldErrorCode.INVALID_FORMAT, "표시된 견적 확인 값이 필요합니다.");
    }
    requireCheck(body, CONFIRMED);
    requireCheck(body, REFUND_ACKNOWLEDGED);
    return new QuoteAcknowledgement((int) version, hash);
  }

  private static void requireCheck(JsonNode body, String key) {
    if (!CustomerInput.requiredBoolean(body, key)) {
      throw CustomerInput.invalid(key, FieldErrorCode.NOT_ALLOWED, "확인 항목을 선택해야 합니다.");
    }
  }

  public static void requireEmptyBody(JsonNode body) {
    if (body == null || body.isNull()) {
      return;
    }
    CustomerInput.requireObject(body, Set.of());
  }

  private static int count(JsonNode body, String key) {
    long value = CustomerInput.requiredLong(body, key);
    if (value < 1 || value > COUNT_MAX) {
      throw CustomerInput.invalid(
          key, FieldErrorCode.OUT_OF_RANGE, "1 이상 " + COUNT_MAX + " 이하여야 합니다.");
    }
    return (int) value;
  }
}
