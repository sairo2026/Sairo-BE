package com.sairo.be.domain.home.service;

import com.sairo.be.global.support.HmacSupport;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class PushAudience {

  private static final Pattern OFFICE_ID = Pattern.compile("[1-9][0-9]{0,17}");

  private final boolean everyone;
  private final List<Long> offices;

  public PushAudience(
      @Value("${sairo.push.audience:LISTED}") String audience,
      @Value("${sairo.push.office-ids:}") String officeIds) {
    String scope = audience.strip();
    if (!List.of("", "LISTED", "ALL").contains(scope)) {
      throw new IllegalStateException("SAIRO_PUSH_AUDIENCE는 LISTED 또는 ALL이어야 합니다.");
    }
    this.everyone = scope.equals("ALL");
    this.offices = parse(officeIds.strip());
  }

  private static List<Long> parse(String officeIds) {
    if (officeIds.isEmpty()) {
      return List.of();
    }
    return Arrays.stream(officeIds.split(",", -1))
        .map(String::strip)
        .map(
            id -> {
              if (!OFFICE_ID.matcher(id).matches()) {
                throw new IllegalStateException("SAIRO_PUSH_OFFICE_IDS는 쉼표로 나눈 사무소 번호여야 합니다.");
              }
              return Long.valueOf(id);
            })
        .distinct()
        .sorted()
        .toList();
  }

  public boolean everyone() {
    return everyone;
  }

  public boolean nobody() {
    return !everyone && offices.isEmpty();
  }

  public List<Long> offices() {
    return offices;
  }

  public boolean includes(Long officeId) {
    return everyone || (officeId != null && offices.contains(officeId));
  }

  String feedName() {
    return "PUSH:"
        + (everyone ? "ALL" : HmacSupport.sha256Hex(offices.toString()).substring(0, 14));
  }
}
