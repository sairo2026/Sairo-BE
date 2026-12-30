package com.sairo.be.domain.ops.dto.response;

import java.time.OffsetDateTime;

public record OpsConsentStatus(
    long officeId,
    String currentNoticeVersion,
    String currentProviderListVersion,
    PurposeStatus required,
    PurposeStatus optional) {

  public record PurposeStatus(String state, Evidence lastConsent, Evidence lastWithdrawal) {}

  public record Evidence(
      OffsetDateTime recordedAt, String noticeVersion, String providerListVersion) {}
}
