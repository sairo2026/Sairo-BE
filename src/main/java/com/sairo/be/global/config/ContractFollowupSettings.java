package com.sairo.be.global.config;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ContractFollowupSettings {

  static final String FROM = "sairo.contract.followup-extended-from";

  private final boolean extended;
  private final LocalDate from;

  public ContractFollowupSettings(
      @Value("${sairo.contract.followup-extended-enabled:false}") boolean extended,
      @Value("${" + FROM + ":}") String from) {
    this.extended = extended;
    this.from = extended ? parse(from) : LocalDate.EPOCH;
  }

  public boolean extended() {
    return extended;
  }

  public LocalDate from() {
    return from;
  }

  private static LocalDate parse(String value) {
    try {
      return LocalDate.parse(value.strip());
    } catch (DateTimeParseException e) {
      throw new IllegalStateException(FROM + "에 계약 일정 업무를 시작할 날짜(yyyy-MM-dd)가 필요합니다.", e);
    }
  }
}
