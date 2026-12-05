package com.sairo.be.global.security;

import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.util.UUID;

public final class OperatorTrustedDeviceState {
  private static final String DEVICE_ID = "OPS_TRUSTED_DEVICE_ID";
  private static final String MFA_UNTIL = "OPS_TRUST_ENROLLMENT_MFA_UNTIL";

  private OperatorTrustedDeviceState() {}

  public static void verifiedMfa(HttpSession session, Instant now) {
    session.setAttribute(MFA_UNTIL, now.plus(OperatorStepUpState.VALIDITY));
  }

  public static boolean hasFreshMfa(HttpSession session, Instant now) {
    return session.getAttribute(MFA_UNTIL) instanceof Instant until && now.isBefore(until);
  }

  public static UUID deviceId(HttpSession session) {
    return session != null && session.getAttribute(DEVICE_ID) instanceof UUID id ? id : null;
  }

  public static void bind(HttpSession session, UUID deviceId) {
    session.setAttribute(DEVICE_ID, deviceId);
    session.removeAttribute(MFA_UNTIL);
  }
}
