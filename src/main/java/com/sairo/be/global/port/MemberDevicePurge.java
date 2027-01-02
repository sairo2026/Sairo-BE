package com.sairo.be.global.port;

/** 세션이 끝나거나 다른 사람으로 바뀔 때 그 로그인으로 등록한 모바일 기기를 지운다. */
public interface MemberDevicePurge {

  int purgeAll(Long userId);

  int purgeForOffice(Long userId, Long officeId);

  int purgeForSession(Long userId, String sessionHash);

  /** 앞 로그인의 기기 가운데 다른 사람 것은 지우고 같은 사람 것은 새 로그인으로 옮긴다. 지운 수를 돌려준다. */
  int moveSession(String previousHash, Long userId, String currentHash);
}
