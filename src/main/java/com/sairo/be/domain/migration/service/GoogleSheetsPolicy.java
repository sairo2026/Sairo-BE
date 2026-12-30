package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.response.ImportBatchListResponse.GoogleSheets;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class GoogleSheetsPolicy {

  static final String SCOPE = "https://www.googleapis.com/auth/drive.file";

  private final GoogleSheets settings;

  public GoogleSheetsPolicy(
      @Value("${sairo.google-sheets.enabled:false}") boolean enabled,
      @Value("${sairo.google-sheets.client-id:}") String clientId,
      @Value("${sairo.google-sheets.picker-api-key:}") String pickerApiKey,
      @Value("${sairo.google-sheets.app-id:}") String appId,
      @Value("${sairo.google-sheets.api-base-url:}") String apiBaseUrl,
      @Value("${sairo.google-sheets.oauth-base-url:}") String oauthBaseUrl) {
    boolean google =
        (apiBaseUrl.isBlank() || apiBaseUrl.equals(GoogleDriveClient.API_URL))
            && (oauthBaseUrl.isBlank() || oauthBaseUrl.equals(GoogleDriveClient.OAUTH_URL));
    if (enabled && !google) {
      log.error("구글 시트 주소 설정에 구글이 아닌 값이 있어 이 기능을 끕니다.");
    }
    this.settings =
        enabled && google && !clientId.isBlank() && !pickerApiKey.isBlank() && !appId.isBlank()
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
