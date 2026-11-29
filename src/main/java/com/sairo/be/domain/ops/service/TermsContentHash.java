package com.sairo.be.domain.ops.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 약관 카탈로그 content_hash의 계산 규칙이다. 프런트엔드 법적 문서 본문 상수를 개행 LF로 맞추고 UTF-8로 인코딩한 SHA-256 소문자 16진수다.
 * V30~V32가 이 규칙으로 해시를 넣었다. 줄 끝 공백이나 마지막 개행은 지우지 않는다.
 */
public final class TermsContentHash {

  private TermsContentHash() {}

  public static String of(String body) {
    String normalized = body.replace("\r\n", "\n").replace('\r', '\n');
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(normalized.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
