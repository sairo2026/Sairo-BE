package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.InvoiceStatus;
import java.time.Instant;
import java.util.Optional;

record BeforeSend(InvoiceStatus invoiceStatus, Instant retryAt, Instant endedAt) {

  static final String MARK = "NOT_SENT_YET";

  String mark() {
    return String.join(
        " ", MARK, invoiceStatus.name(), String.valueOf(retryAt), String.valueOf(endedAt));
  }

  static Optional<BeforeSend> read(String mark) {
    String[] parts = mark == null ? new String[0] : mark.split(" ");
    return parts.length == 4 && parts[0].equals(MARK)
        ? Optional.of(
            new BeforeSend(InvoiceStatus.valueOf(parts[1]), instant(parts[2]), instant(parts[3])))
        : Optional.empty();
  }

  private static Instant instant(String value) {
    return value.equals("null") ? null : Instant.parse(value);
  }
}
