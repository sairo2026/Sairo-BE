package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.dto.response.GuestLinkConsentResponse;
import com.sairo.be.domain.legal.repository.CompanyServiceInfoRepository;
import com.sairo.be.global.config.CompanyProperties;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class GuestLinkConsentViewFactory {

  private final CompanyServiceInfoRepository infoRepository;
  private final CompanyProperties properties;
  private final Clock clock;

  public GuestLinkConsentViewFactory(
      CompanyServiceInfoRepository infoRepository, CompanyProperties properties, Clock clock) {
    this.infoRepository = infoRepository;
    this.properties = properties;
    this.clock = clock;
  }

  public GuestLinkConsentResponse view(
      GuestLinkConsentCatalog.Purpose purpose,
      int retentionDays,
      String officeName,
      String officeContactPhone) {
    GuestLinkConsentCatalog.Copy copy = GuestLinkConsentCatalog.of(purpose);
    Map<String, String> values = new HashMap<>();
    values.put(GuestLinkConsentCatalog.VAR_RETENTION_DAYS, String.valueOf(retentionDays));
    values.put(GuestLinkConsentCatalog.VAR_OFFICE_NAME, clean(officeName));
    values.put(GuestLinkConsentCatalog.VAR_OFFICE_CONTACT, clean(officeContactPhone));
    values.put(GuestLinkConsentCatalog.VAR_OPERATOR_NAME, operatorName());
    List<GuestLinkConsentResponse.Item> items =
        copy.items().stream()
            .map(
                item ->
                    new GuestLinkConsentResponse.Item(
                        item.code(),
                        item.label(),
                        GuestLinkConsentCatalog.fill(item.text(), values)))
            .toList();
    List<String> unresolved = new ArrayList<>();
    for (GuestLinkConsentCatalog.Item item : copy.items()) {
      for (Map.Entry<String, String> entry : values.entrySet()) {
        if (entry.getValue() == null
            && item.text().contains("{" + entry.getKey() + "}")
            && !unresolved.contains(entry.getKey())) {
          unresolved.add(entry.getKey());
        }
      }
    }
    return new GuestLinkConsentResponse(
        copy.purposeCode(),
        copy.version(),
        copy.checkText(),
        items,
        retentionDays,
        unresolved,
        copy.sourceText(),
        copy.contentHash());
  }

  private String operatorName() {
    return infoRepository
        .findLatestPublished(clock.instant())
        .map(info -> clean(info.getBusinessName()))
        .orElseGet(() -> clean(properties.businessName()));
  }

  private static String clean(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }
}
