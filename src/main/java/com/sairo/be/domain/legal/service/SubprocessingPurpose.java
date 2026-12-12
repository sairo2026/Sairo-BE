package com.sairo.be.domain.legal.service;

public enum SubprocessingPurpose {
  SERVICE_INFRA("REQUIRED"),
  CUSTOMER_EMAIL_VERIFICATION("OPTIONAL");

  private final String requirementType;

  SubprocessingPurpose(String requirementType) {
    this.requirementType = requirementType;
  }

  public String requirementType() {
    return requirementType;
  }
}
