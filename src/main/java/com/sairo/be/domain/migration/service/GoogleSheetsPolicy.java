package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.response.ImportBatchListResponse.GoogleSheets;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class GoogleSheetsPolicy {

  static final String SCOPE = "https://www.googleapis.com/auth/drive.file";

  private final GoogleSheets settings;

  public GoogleSheetsPolicy(
      @Value("${sairo.google-sheets.enabled:false}") boolean enabled,
      @Value("${sairo.google-sheets.client-id:}") String clientId,
      @Value("${sairo.google-sheets.picker-api-key:}") String pickerApiKey,
      @Value("${sairo.google-sheets.app-id:}") String appId) {
    this.settings =
        enabled && !clientId.isBlank() && !pickerApiKey.isBlank() && !appId.isBlank()
            ? new GoogleSheets(clientId.strip(), pickerApiKey.strip(), appId.strip(), SCOPE)
            : null;
  }

  public GoogleSheets describe() {
    return settings;
  }

  public void requireEnabled() {
    if (settings == null) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }
}
