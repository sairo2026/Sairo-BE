package com.sairo.be.global.port.prod;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.PortUnreachableException;
import java.net.UnknownHostException;
import java.util.Set;
import javax.net.ssl.SSLHandshakeException;

final class MailNetworkFailure {

  private static final String[] PRE_REQUEST_PACKAGES = {
    "software.amazon.awssdk.auth.",
    "software.amazon.awssdk.http.auth.",
    "software.amazon.awssdk.identity."
  };

  private MailNetworkFailure() {}

  /** 원인 사슬의 예외 형식만 보고, 요청이 서버로 가기 전에 실패했음이 확실한지 판단한다. 메시지는 읽지 않는다. */
  static boolean requestNotSent(Throwable failure) {
    Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
      if (t instanceof UnknownHostException
          || t instanceof ConnectException
          || t instanceof NoRouteToHostException
          || t instanceof PortUnreachableException
          || t instanceof SSLHandshakeException
          || isConnectTimeout(t)
          || raisedWhileResolvingCredentials(t)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isConnectTimeout(Throwable t) {
    for (Class<?> type = t.getClass(); type != null; type = type.getSuperclass()) {
      String name = type.getSimpleName();
      if (name.equals("ConnectTimeoutException")
          || name.equals("HttpConnectTimeoutException")
          || name.equals("ConnectionPoolTimeoutException")) {
        return true;
      }
    }
    return false;
  }

  private static boolean raisedWhileResolvingCredentials(Throwable t) {
    for (StackTraceElement frame : t.getStackTrace()) {
      for (String prefix : PRE_REQUEST_PACKAGES) {
        if (frame.getClassName().startsWith(prefix)) {
          return true;
        }
      }
      if (frame.getClassName().startsWith("software.amazon.awssdk.core.")) {
        return false;
      }
    }
    return false;
  }
}
