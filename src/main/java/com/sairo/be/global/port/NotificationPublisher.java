package com.sairo.be.global.port;

import java.util.List;
import java.util.Optional;

/** 알림함(notification 표)에 수신자별 알림을 남기는 진입점이다. 외부 전달은 NotificationChannelSender가 맡는다. */
public interface NotificationPublisher {

  String EMAIL_FOOTER = "\n\n이 메일은 서비스 이용에 필요한 안내입니다. 알림함에서도 같은 내용을 볼 수 있습니다.";

  /** 수신 설정으로 꺼진 종류면 아무것도 남기지 않고 빈 값을 돌려준다. */
  Optional<Long> publish(Notice notice);

  Optional<Long> publishWithoutFailingCaller(Notice notice);

  /** 소속 ID의 사용자에게 남긴다. notice의 recipientUserId는 무시한다. */
  Optional<Long> publishToMembership(Long membershipId, Notice notice);

  /** 사무소의 승인된 대표 모두에게 같은 알림을 남긴다. */
  List<Long> publishToOwners(Long officeId, Notice notice);

  /** 이동 대상이 같은 종류의 알림을 알림함에서 지운다. 더는 유효하지 않은 안내를 거두는 데 쓰고 지운 알림 수를 돌려준다. */
  int retract(String type, String targetType, Long targetId);

  /** eventCode, emailSubject, emailBody는 메일 전달에만 쓰며 비워 두면 알림 종류별 공통 제목과 알림함 문구로 보낸다. */
  record Notice(
      Long officeId,
      Long recipientUserId,
      String type,
      String message,
      String targetType,
      Long targetId,
      String eventCode,
      String emailSubject,
      String emailBody) {

    public Notice(
        Long officeId,
        Long recipientUserId,
        String type,
        String message,
        String targetType,
        Long targetId) {
      this(officeId, recipientUserId, type, message, targetType, targetId, null, null, null);
    }
  }
}
