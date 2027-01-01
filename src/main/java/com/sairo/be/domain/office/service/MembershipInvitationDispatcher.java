package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.repository.MembershipInvitationRepository.Ref;
import com.sairo.be.global.support.AfterCommit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class MembershipInvitationDispatcher implements DisposableBean {

  private final MembershipInvitationRunner runner;
  private final boolean async;
  private final ExecutorService pool =
      Executors.newFixedThreadPool(
          2,
          runnable -> {
            Thread thread = new Thread(runnable, "membership-invitation");
            thread.setDaemon(true);
            return thread;
          });

  public MembershipInvitationDispatcher(
      MembershipInvitationRunner runner,
      @Value("${sairo.office.invitation-dispatch:async}") String mode) {
    this.runner = runner;
    this.async = !"sync".equals(mode);
  }

  public void dispatchAfterCommit(Ref ref) {
    AfterCommit.run(() -> dispatch(ref));
  }

  private void dispatch(Ref ref) {
    if (!async) {
      runner.run(ref);
      return;
    }
    try {
      pool.execute(() -> runner.run(ref));
    } catch (RejectedExecutionException e) {
      log.warn("직원 초대 처리를 다음 예약 작업으로 미룬다 invitationId={}", ref.id());
    }
  }

  @Override
  public void destroy() {
    pool.shutdown();
  }
}
