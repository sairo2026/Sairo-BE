package com.sairo.be.global.security;

public final class RoleGroup {

  public static final String OWNER = "OWNER";
  public static final String STAFF = "STAFF";

  private RoleGroup() {}

  public static String of(String role) {
    if (role == null) {
      return null;
    }
    return "OWNER".equals(role) ? OWNER : STAFF;
  }
}
