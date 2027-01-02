package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.port.MemberNoticeJob;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
class MemberNoticeWorkerIntegrationTest extends AuthIntegrationTestBase {

  private record Job(String name, Runnable work) implements MemberNoticeJob {

    @Override
    public boolean enabled() {
      return true;
    }

    @Override
    public Duration interval() {
      return Duration.ofMillis(150);
    }

    @Override
    public void run() {
      work.run();
    }
  }

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;

  private MemberNoticeWorker worker(MemberNoticeJob... jobs) {
    return new MemberNoticeWorker("MEMBER", false, List.of(jobs), Clock.systemUTC(), jdbcTemplate);
  }

  @Test
  void 두_서버가_같은_작업을_동시에_돌리지_않고_실패해도_다음에_다시_돈다() throws Exception {
    AtomicInteger active = new AtomicInteger();
    AtomicBoolean overlapped = new AtomicBoolean();
    CountDownLatch runs = new CountDownLatch(6);
    Job job =
        new Job(
            "worker-test",
            () -> {
              if (active.incrementAndGet() > 1) {
                overlapped.set(true);
              }
              try {
                Thread.sleep(60);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                active.decrementAndGet();
                runs.countDown();
              }
              throw new IllegalStateException("합성 실패");
            });
    MemberNoticeWorker first = worker(job);
    MemberNoticeWorker second = worker(job);
    try {
      first.start();
      second.start();
      assertThat(runs.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(overlapped).isFalse();
    } finally {
      first.destroy();
      second.destroy();
    }
    assertThat(first.running()).isEmpty();
  }

  @Test
  void 회원_역할로도_작업_잠금을_잡는다() throws Exception {
    DeployedRoles roles = new DeployedRoles(postgres);
    roles.apply();
    try {
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.MEMBER,
          () -> {
            jdbcTemplate.update(
                "INSERT INTO shedlock (name, lock_until, locked_at, locked_by) VALUES"
                    + " ('member-notice-role', now(), now(), 'test') ON CONFLICT (name) DO"
                    + " UPDATE SET lock_until = now()");
            jdbcTemplate.queryForList(
                "SELECT name FROM shedlock WHERE name = 'member-notice-role'");
          });
    } finally {
      roles.remove();
    }
  }
}
