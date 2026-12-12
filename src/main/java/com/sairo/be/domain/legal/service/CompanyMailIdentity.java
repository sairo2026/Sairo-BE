package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.repository.CompanyServiceInfoRepository;
import com.sairo.be.global.config.CompanyProperties;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 안내 메일 하단의 보낸 곳 문구를 공개 회사 정보와 같은 출처로 만든다. 게시된 최신 회사 정보가 있으면 그것을, 없으면 설정 값을 쓴다. */
@Profile("!migrate")
@Component
public class CompanyMailIdentity {

  private final CompanyServiceInfoRepository infoRepository;
  private final CompanyProperties properties;
  private final Clock clock;

  public CompanyMailIdentity(
      CompanyServiceInfoRepository infoRepository, CompanyProperties properties, Clock clock) {
    this.infoRepository = infoRepository;
    this.properties = properties;
    this.clock = clock;
  }

  public Optional<String> senderLine() {
    return infoRepository
        .findLatestPublished(clock.instant())
        .map(
            info ->
                compose(
                    info.getBusinessName(),
                    info.getRepresentativeName(),
                    info.getBusinessNumber(),
                    info.getSupportEmail()))
        .orElseGet(() -> fromProperties(properties));
  }

  public static Optional<String> fromProperties(CompanyProperties properties) {
    return compose(
        properties.businessName(),
        properties.representativeName(),
        properties.businessNumber(),
        properties.supportEmail());
  }

  public static Optional<String> compose(
      String businessName, String representativeName, String businessNumber, String supportEmail) {
    List<String> parts = new ArrayList<>();
    String name = clean(businessName);
    String representative = clean(representativeName);
    if (name != null && representative != null) {
      parts.add(name + " 대표 " + representative);
    } else if (name != null) {
      parts.add(name);
    }
    String number = clean(businessNumber);
    if (number != null) {
      parts.add("사업자등록번호 " + number);
    }
    String support = clean(supportEmail);
    if (support != null) {
      parts.add("문의 " + support);
    }
    return parts.isEmpty() ? Optional.empty() : Optional.of(String.join(" / ", parts));
  }

  private static String clean(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }
}
