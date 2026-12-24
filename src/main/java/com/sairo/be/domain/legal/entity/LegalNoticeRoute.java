package com.sairo.be.domain.legal.entity;

import java.util.Arrays;
import java.util.Optional;

public enum LegalNoticeRoute {
  SIGNUP("LN_SIGNUP_ROLE_SCOPE", ConfirmationMethod.CHECKBOX, false),
  OFFICE_REGISTER("LN_OFFICE_OWNER_DUTY", ConfirmationMethod.CHECKBOX, false),
  STAFF_REQUEST("LN_STAFF_ACCOUNT_SCOPE", ConfirmationMethod.CHECKBOX, false),
  INVITE_ACCEPT("LN_STAFF_ACCOUNT_SCOPE", ConfirmationMethod.CHECKBOX, false),
  STAFF_APPROVE("LN_APPROVE_RESPONSIBILITY", ConfirmationMethod.CHECKBOX, false),
  EXISTING_USER_NOTICE("LN_ROLE_CHANGE_NOTICE", ConfirmationMethod.BUTTON, true);

  public enum ConfirmationMethod {
    CHECKBOX,
    BUTTON
  }

  private final String itemCode;
  private final ConfirmationMethod method;
  private final boolean standalone;

  LegalNoticeRoute(String itemCode, ConfirmationMethod method, boolean standalone) {
    this.itemCode = itemCode;
    this.method = method;
    this.standalone = standalone;
  }

  public String itemCode() {
    return itemCode;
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
