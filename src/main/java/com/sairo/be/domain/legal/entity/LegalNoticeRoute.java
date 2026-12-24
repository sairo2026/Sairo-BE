package com.sairo.be.domain.legal.entity;

import java.util.Arrays;
import java.util.Optional;

public enum LegalNoticeRoute {
  SIGNUP("LN_SIGNUP_ROLE_SCOPE", OfficeRule.NONE, ConfirmationMethod.CHECKBOX),
  OFFICE_REGISTER("LN_OFFICE_OWNER_DUTY", OfficeRule.NONE, ConfirmationMethod.CHECKBOX),
  STAFF_REQUEST("LN_STAFF_ACCOUNT_SCOPE", OfficeRule.OPTIONAL, ConfirmationMethod.CHECKBOX),
  INVITE_ACCEPT("LN_STAFF_ACCOUNT_SCOPE", OfficeRule.OPTIONAL, ConfirmationMethod.CHECKBOX),
  STAFF_APPROVE("LN_APPROVE_RESPONSIBILITY", OfficeRule.REQUIRED, ConfirmationMethod.CHECKBOX),
  EXISTING_USER_NOTICE("LN_ROLE_CHANGE_NOTICE", OfficeRule.NONE, ConfirmationMethod.BUTTON);

  public enum OfficeRule {
    NONE,
    OPTIONAL,
    REQUIRED
  }

  public enum ConfirmationMethod {
    CHECKBOX,
    BUTTON
  }

  private final String itemCode;
  private final OfficeRule officeRule;
  private final ConfirmationMethod method;

  LegalNoticeRoute(String itemCode, OfficeRule officeRule, ConfirmationMethod method) {
    this.itemCode = itemCode;
    this.officeRule = officeRule;
    this.method = method;
  }

  public String itemCode() {
    return itemCode;
  }

  public OfficeRule officeRule() {
    return officeRule;
  }

  public ConfirmationMethod method() {
    return method;
  }

  public static Optional<LegalNoticeRoute> fromCode(String code) {
    return Arrays.stream(values()).filter(route -> route.name().equals(code)).findFirst();
  }
}
