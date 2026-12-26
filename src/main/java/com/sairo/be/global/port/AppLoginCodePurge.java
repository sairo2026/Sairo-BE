package com.sairo.be.global.port;

/** 세션이 한꺼번에 끝나는 경우에 그 계정의 미사용 앱 로그인 코드를 지운다. */
public interface AppLoginCodePurge {

  int purgeAll(Long userId);
}
