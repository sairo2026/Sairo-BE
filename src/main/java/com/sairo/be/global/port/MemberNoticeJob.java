package com.sairo.be.global.port;

import java.time.Duration;

public interface MemberNoticeJob {

  String name();

  boolean enabled();

  Duration interval();

  void run();

  default void stop() {}
}
