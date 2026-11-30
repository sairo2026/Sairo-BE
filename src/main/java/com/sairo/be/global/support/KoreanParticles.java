package com.sairo.be.global.support;

/** 낱말 끝 글자의 받침에 맞춰 조사를 붙인다. */
public final class KoreanParticles {

  private static final char FIRST_SYLLABLE = '가';
  private static final char LAST_SYLLABLE = '힣';
  private static final int FINAL_CONSONANTS = 28;
  private static final int RIEUL = 8;

  private KoreanParticles() {}

  /** 받침이 없거나 ㄹ 받침이면 '로', 그 밖의 받침이면 '으로'를 붙인다. 한글 음절로 끝나지 않으면 '(으)로'를 붙인다. */
  public static String withEuro(String word) {
    String value = word == null ? "" : word;
    if (value.isEmpty()) {
      return value + "(으)로";
    }
    char last = value.charAt(value.length() - 1);
    if (last < FIRST_SYLLABLE || last > LAST_SYLLABLE) {
      return value + "(으)로";
    }
    int finalConsonant = (last - FIRST_SYLLABLE) % FINAL_CONSONANTS;
    return value + (finalConsonant == 0 || finalConsonant == RIEUL ? "로" : "으로");
  }
}
