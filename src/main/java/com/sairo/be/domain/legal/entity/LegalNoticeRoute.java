package com.sairo.be.domain.legal.entity;

import java.util.Arrays;
import java.util.Optional;

public enum LegalNoticeRoute {
  SIGNUP("LN_SIGNUP_ROLE_SCOPE", OfficeRule.NONE, ConfirmationMethod.CHECKBOX, false),
  OFFICE_REGISTER("LN_OFFICE_OWNER_DUTY", OfficeRule.NONE, ConfirmationMethod.CHECKBOX, false),
  STAFF_REQUEST("LN_STAFF_ACCOUNT_SCOPE", OfficeRule.OPTIONAL, ConfirmationMethod.CHECKBOX, true),
  INVITE_ACCEPT("LN_STAFF_ACCOUNT_SCOPE", OfficeRule.OPTIONAL, ConfirmationMethod.CHECKBOX, true),
  STAFF_APPROVE(
      "LN_APPROVE_RESPONSIBILITY", OfficeRule.REQUIRED, ConfirmationMethod.CHECKBOX, true),
  EXISTING_USER_NOTICE("LN_ROLE_CHANGE_NOTICE", OfficeRule.NONE, ConfirmationMethod.BUTTON, true);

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
  private final boolean standalone;

  LegalNoticeRoute(
      String itemCode, OfficeRule officeRule, ConfirmationMethod method, boolean standalone) {
    this.itemCode = itemCode;
    this.officeRule = officeRule;
    this.method = method;
    this.standalone = standalone;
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

  public boolean standalone() {
    return standalone;
  }

  public static Optional<LegalNoticeRoute> fromCode(String code) {
    return Arrays.stream(values()).filter(route -> route.name().equals(code)).findFirst();
  }
}
