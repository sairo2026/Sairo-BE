package com.sairo.be.global.port;

/** 세션이 한꺼번에 끝나는 경우(탈퇴·접근정지·회수·사무소 폐쇄·비밀번호 재설정·카카오 연결 해제)에 그 계정의 모바일 기기 등록을 지운다. */
public interface MemberDevicePurge {

  int purgeAll(Long userId);

  int purgeForOffice(Long userId, Long officeId);

  int purgeForSession(Long userId, String sessionHash);

  int purgeForOpaqueSession(Long userId, String opaqueSessionId);

  int moveSession(String previousHash, Long userId, String currentHash);
}
