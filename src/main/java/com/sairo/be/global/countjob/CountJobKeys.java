package com.sairo.be.global.countjob;

/** 정확 건수 작업의 조건 키를 만든다. 값이 없는 것과 글자 "null"을 구별하도록 길이를 앞에 붙인다. */
public final class CountJobKeys {

  private CountJobKeys() {}

  public static String part(String value) {
    return value == null ? "~" : value.length() + ":" + value;
  }
}
