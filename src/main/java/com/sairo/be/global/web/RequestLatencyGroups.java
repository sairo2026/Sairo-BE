package com.sairo.be.global.web;

import java.util.List;
import java.util.Map;

/** 경로 패턴 앞부분을 고정된 몇 개 묶음으로만 나눈다. 묶음 이름은 정해진 목록뿐이라 개인정보와 경로 원문이 지표에 들어가지 않는다. */
final class RequestLatencyGroups {

  static final String OTHER = "other";

  private static final Map<String, List<String>> PREFIXES =
      Map.of(
          "customers", List.of("/api/customers", "/api/customer-"),
          "properties", List.of("/api/properties", "/api/property-"),
          "imports", List.of("/api/import-batches", "/api/import-support"),
          "billing",
              List.of("/api/subscriptions", "/api/billing", "/api/invoices", "/api/payments"),
          "visits",
              List.of("/api/visit-", "/api/coordinations", "/api/property-access", "/api/approver"),
          "auth", List.of("/api/auth"),
          "home", List.of("/api/home", "/api/notifications", "/api/tasks"),
          "office", List.of("/api/offices", "/api/memberships"));

  private RequestLatencyGroups() {}

  static String of(String pattern) {
    if (pattern == null) {
      return OTHER;
    }
    for (Map.Entry<String, List<String>> entry : PREFIXES.entrySet()) {
      for (String prefix : entry.getValue()) {
        if (pattern.equals(prefix) || pattern.startsWith(prefix) && isBoundary(pattern, prefix)) {
          return entry.getKey();
        }
      }
    }
    return OTHER;
  }

  private static boolean isBoundary(String pattern, String prefix) {
    if (prefix.endsWith("-")) {
      return true;
    }
    char next = pattern.charAt(prefix.length());
    return next == '/' || next == '-' || next == '{';
  }

  static String kind(String method) {
    return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) ? "read" : "write";
  }
}
