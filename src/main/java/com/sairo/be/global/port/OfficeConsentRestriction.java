package com.sairo.be.global.port;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.List;
import java.util.Map;

public interface OfficeConsentRestriction {

  String CUSTOMER_DATA_SAVE = "CUSTOMER_DATA_SAVE";
  String NEW_VISIT_LINK = "NEW_VISIT_LINK";
  String CONSENT_PATH = "/api/offices/current/subprocessing-consent";
  List<String> ALLOWED_TASKS =
      List.of(
          "VIEW",
          "EXPORT",
          "RETURN",
          "PRIVACY_REQUEST",
          "CORRECTION",
          "DELETION",
          "LINK_REVOKE",
          "LINK_REISSUE",
          "LINK_EXTEND",
          "VISIT_CANCEL",
          "CONSENT_WITHDRAWAL",
          "SUBSCRIPTION_BILLING",
          "CONSENT_SCREEN",
          "SUPPORT_INQUIRY",
          "EXISTING_LINK_RESPONSE");

  /** 재위탁 필수 동의가 없어 고객 개인정보의 사무소 쪽 신규 저장·수정을 막아야 하는지 돌려준다. */
  boolean customerDataWriteBlocked(Long officeId);

  default void requireWriteAllowed(Long officeId, String restrictedKind) {
    if (customerDataWriteBlocked(officeId)) {
      throw BusinessException.withDetails(
          ErrorCode.SUBPROCESSING_CONSENT_REQUIRED,
          Map.of(
              "restrictedKind", restrictedKind,
              "consentPath", CONSENT_PATH,
              "allowedTasks", ALLOWED_TASKS));
    }
  }
}
