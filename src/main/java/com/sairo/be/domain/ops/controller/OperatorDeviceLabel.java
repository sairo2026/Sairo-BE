package com.sairo.be.domain.ops.controller;

/** 신뢰 기기 목록에서 알아볼 수 있도록 User-Agent에서 브라우저와 운영체제만 뽑아 짧은 이름을 만든다. */
final class OperatorDeviceLabel {

  private OperatorDeviceLabel() {}

  static String of(String userAgent) {
    String agent = userAgent == null ? "" : userAgent;
    String browser =
        agent.contains("Edg/")
            ? "Edge"
            : agent.contains("Whale/")
                ? "Whale"
                : agent.contains("Firefox/")
                    ? "Firefox"
                    : agent.contains("Chrome/") || agent.contains("CriOS/")
                        ? "Chrome"
                        : agent.contains("Safari/") ? "Safari" : "브라우저";
    String system =
        agent.contains("Windows")
            ? "Windows"
            : agent.contains("iPhone") || agent.contains("iPad")
                ? "iOS"
                : agent.contains("Android")
                    ? "Android"
                    : agent.contains("Mac OS X") ? "Mac" : agent.contains("Linux") ? "Linux" : "";
    String label = system.isEmpty() ? browser : browser + " · " + system;
    return "자동 등록 · " + label;
  }
}
