package com.sairo.be.domain.task.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.task.repository.HandoverRepository;
import com.sairo.be.domain.task.repository.HandoverRepository.DueDelegation;
import com.sairo.be.global.support.MemberNoticeWorker;
import com.sairo.be.global.support.WorkHandoffSwitch;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

class WorkDelegationReturnJobTest {

  private final HandoverRepository repository = mock(HandoverRepository.class);
  private final WorkDelegationReturns returns = mock(WorkDelegationReturns.class);

  private WorkDelegationReturnJob job() {
    return new WorkDelegationReturnJob(
        repository, returns, new WorkHandoffSwitch(true), Clock.systemUTC());
  }

  private List<String> running(String mode, String batch, boolean handoff) {
    Map<String, Object> environment = new HashMap<>();
    environment.put("SAIRO_DB_RUNTIME_MODE", mode);
    environment.put("SAIRO_BATCH_ENABLED", batch);
    if (handoff) {
      environment.put("SAIRO_WORK_HANDOFF_ENABLED", "true");
    }
    List<String> running = new java.util.ArrayList<>();
    new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("server", environment)))
        .withBean(Clock.class, Clock::systemUTC)
        .withBean(JdbcTemplate.class, () -> new JdbcTemplate(mock(DataSource.class)))
        .withBean(HandoverRepository.class, () -> repository)
        .withBean(WorkDelegationReturns.class, () -> returns)
        .withUserConfiguration(
            WorkHandoffSwitch.class, WorkDelegationReturnJob.class, MemberNoticeWorker.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              MemberNoticeWorker worker = context.getBean(MemberNoticeWorker.class);
              worker.start();
              running.addAll(worker.running());
            });
    return running;
  }

  @Test
  void 켠_회원_서버에서만_돈다() {
    assertThat(running("MEMBER", "false", true)).containsExactly("delegation-return");
    assertThat(running("OPERATOR", "true", true)).isEmpty();
    assertThat(running("MEMBER", "false", false)).isEmpty();
    assertThat(running("LEGACY", "true", false)).isEmpty();
  }

  @Test
  void 한_위임이_실패해도_기록하고_다음_위임을_돌린다() {
    when(repository.dueDelegations(any(), anyInt()))
        .thenReturn(List.of(new DueDelegation(1, 10), new DueDelegation(2, 20)));
    when(returns.returnNext(10, 1)).thenThrow(new IllegalStateException("x"));
    doThrow(new IllegalStateException("y")).when(returns).recordFailure(10, 1);
    when(returns.returnNext(20, 2)).thenReturn(true, true, false);

    assertThatCode(() -> job().run()).doesNotThrowAnyException();

    verify(returns).recordFailure(10, 1);
    verify(returns, times(3)).returnNext(20, 2);
  }

  @Test
  void 서버가_내려가면_더_돌리지_않는다() {
    when(repository.dueDelegations(any(), anyInt())).thenReturn(List.of(new DueDelegation(1, 10)));
    WorkDelegationReturnJob job = job();
    job.stop();

    job.run();

    verify(returns, never()).returnNext(10, 1);
  }
}
