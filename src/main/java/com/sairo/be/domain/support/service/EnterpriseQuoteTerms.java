package com.sairo.be.domain.support.service;

import static com.sairo.be.domain.support.entity.EnterpriseQuote.CURRENT_TERMS_COPY_VERSION;

import com.sairo.be.domain.support.dto.response.EnterpriseLeadStatusResponse.CheckItem;
import com.sairo.be.domain.support.dto.response.EnterpriseLeadStatusResponse.QuoteTerms;
import com.sairo.be.domain.support.entity.EnterpriseQuote;
import com.sairo.be.global.support.HmacSupport;
import java.util.List;

final class EnterpriseQuoteTerms {

  private static final List<CheckItem> CHECK_ITEMS =
      List.of(
          new CheckItem("SERVICE_SCOPE_CONFIRMED", "이 견적의 서비스 범위를 확인했습니다."),
          new CheckItem("REFUND_TERMS_ACKNOWLEDGED", "이 견적의 취소·환불 조건을 확인했습니다."));

  private EnterpriseQuoteTerms() {}

  record Disclosure(QuoteTerms terms, String hash) {}

  static Disclosure describe(EnterpriseQuote quote) {
    if (!CURRENT_TERMS_COPY_VERSION.equals(quote.getCustomerTermsCopyVersion())) {
      return null;
    }
    QuoteTerms copy =
        new QuoteTerms(
            CURRENT_TERMS_COPY_VERSION,
            quote.getOfficeCount(),
            quote.getSeatCount(),
            quote.getTaxAmount(),
            quote.getDeliveryDueAt(),
            quote.getPaymentMethod(),
            quote.getServiceScope(),
            quote.getRefundTerms(),
            CHECK_ITEMS);
    StringBuilder canonical = new StringBuilder();
    List.of(
            copy.copyVersion(),
            quote.getLeadId().toString(),
            quote.getId().toString(),
            Integer.toString(quote.getVersionNo()),
            Long.toString(quote.getAmount()),
            quote.getExpiresAt().toString(),
            Integer.toString(copy.officeCount()),
            Integer.toString(copy.seatCount()),
            Long.toString(copy.taxAmount()),
            copy.deliveryDueAt().toString(),
            copy.paymentMethod(),
            copy.serviceScope(),
            copy.refundTerms())
        .forEach(value -> appendField(canonical, value));
    for (CheckItem item : copy.checkItems()) {
      appendField(canonical, item.code());
      appendField(canonical, item.text());
    }
    return new Disclosure(copy, HmacSupport.sha256Hex(canonical.toString()));
  }

  // UTF-8 SHA-256 over length-prefixed, ordered fields, including exact displayed text.
  private static void appendField(StringBuilder destination, String value) {
    destination.append(value.length()).append(':').append(value);
  }
}
