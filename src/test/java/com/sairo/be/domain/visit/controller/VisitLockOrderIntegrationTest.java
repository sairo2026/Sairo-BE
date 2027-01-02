package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.ScheduleLockKeys;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class VisitLockOrderIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private TransactionTemplate transaction;
  @Autowired private AdvisoryLock advisoryLock;

  private record Duplicates(SelectionFixture confirmed, SelectionFixture pending) {}

  private Duplicates duplicates() throws Exception {
    SelectionFixture confirmed = confirmed();
    RequestFixture other =
        requestFixture(
            staffIn(confirmed.base().owner().office(), OfficeMembershipRole.AGENT), true, true);
    long requestId = submit(other);
    return new Duplicates(
        confirmed,
        new SelectionFixture(
            other,
            requestId,
            issueApproverToken(other.cookie(), other.propertyId(), other.approvalId())));
  }

  private ResultActions merge(Duplicates two, boolean keepConfirmed) throws Exception {
    long confirmed = two.confirmed().base().customer();
    long pending = two.pending().base().customer();
    return postVersioned(
        "/api/customers/merge",
        "{\"primaryCustomerId\":"
            + (keepConfirmed ? confirmed : pending)
            + ",\"mergedCustomerId\":"
            + (keepConfirmed ? pending : confirmed)
            + ",\"conflictResolutionNote\":\"중복 등록\",\"mergedCustomerVersion\":1}",
        two.confirmed().cookie(),
        1);
  }

  private long mergedCustomers(Duplicates two) {
    return count(
        "SELECT count(*) FROM customer_merge_log WHERE merged_customer_id IN (?, ?)",
        two.confirmed().base().customer(),
        two.pending().base().customer());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 병합이_먼저_저장되면_겹치는_시간의_승인자_선택은_확정되지_않는다(boolean keepConfirmed) throws Exception {
    Duplicates two = duplicates();

    ResultActions selected =
        during(
            () -> merge(two, keepConfirmed).andExpect(status().isOk()),
            () -> selectNow(two.pending().token(), two.pending().requestId()));

    assertThat(mergedCustomers(two)).isEqualTo(1);
    assertThat(scheduleItemCount(two.confirmed().coordinationId())).isEqualTo(1);
    assertThat(scheduleItemCount(two.pending().coordinationId())).isZero();
    selected
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("REVALIDATION_FAILED"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 승인자_선택이_먼저_확정되면_겹치는_방문을_가진_고객은_병합되지_않는다(boolean keepConfirmed) throws Exception {
    Duplicates two = duplicates();

    ResultActions merged =
        during(
            () ->
                selectNow(two.pending().token(), two.pending().requestId())
                    .andExpect(status().isOk()),
            () -> merge(two, keepConfirmed));

    assertThat(scheduleItemCount(two.pending().coordinationId())).isEqualTo(1);
    assertThat(mergedCustomers(two)).isZero();
    assertError(merged, ErrorCode.SCHEDULE_CONFLICT);
  }

  @Test
  void 병합은_고객_행을_기다리는_동안_방문_일정_키를_잡고_있지_않는다() throws Exception {
    Duplicates two = duplicates();
    long office = two.confirmed().base().owner().office().getId();
    var pool = Executors.newSingleThreadExecutor();
    try {
      transaction.executeWithoutResult(
          held -> {
            lockRow("customer", two.confirmed().base().customer());
            lockRow("customer", two.pending().base().customer());
            Future<ResultActions> merging = pool.submit(() -> merge(two, true));
            awaitWaiting(1, List.of(merging));
            assertThat(merging.isDone()).isFalse();
            for (SelectionFixture each : List.of(two.confirmed(), two.pending())) {
              assertThat(
                      advisoryLock.tryLockForTransaction(
                          ScheduleLockKeys.customer(office, each.base().customer())))
                  .isTrue();
            }
          });
    } finally {
      pool.shutdown();
      assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void 승인_철회와_같은_조율의_승인자_선택이_겹쳐도_둘_다_오류_없이_끝난다() throws Exception {
    SelectionFixture s = selectionFixture();
    long version = coordinationVersion(s.coordinationId());

    List<ResultActions> results =
        queued(
            s.coordinationId(),
            List.of(
                () -> revoke(s, s.base().approvalId(), version),
                () -> selectNow(s.token(), s.requestId())));

    results.get(0).andExpect(status().isOk());
    assertThat(results.get(1).andReturn().getResponse().getStatus()).isLessThan(500);
    assertThat(requestStatus(s.requestId())).isNotEqualTo("CONFIRMED");
    assertThat(revoked(s.base().approvalId())).isTrue();
    assertThat(scheduleItemCount(s.coordinationId())).isZero();
  }

  @Test
  void 승인자_선택이_먼저면_철회는_기다렸다가_버전_충돌로_끝난다() throws Exception {
    SelectionFixture s = selectionFixture();
    long version = coordinationVersion(s.coordinationId());

    List<ResultActions> results =
        queued(
            s.coordinationId(),
            List.of(
                () -> selectNow(s.token(), s.requestId()),
                () -> revoke(s, s.base().approvalId(), version)));

    results.get(0).andExpect(status().isOk());
    assertError(results.get(1), ErrorCode.VERSION_CONFLICT);
    assertThat(revoked(s.base().approvalId())).isFalse();
    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 다른_매물의_승인은_잠그지_않고_버전을_먼저_확인한_뒤_찾지_못했다고_답한다() throws Exception {
    SelectionFixture s = selectionFixture();
    RequestFixture other = requestFixture();
    long version = coordinationVersion(s.coordinationId());

    assertError(revoke(s, other.approvalId(), version + 1), ErrorCode.VERSION_CONFLICT);
    transaction.executeWithoutResult(
        held -> {
          lockRow("property_access_approval", other.approvalId());
          var pool = Executors.newSingleThreadExecutor();
          try {
            assertError(
                pool.submit(() -> revoke(s, other.approvalId(), version)).get(20, TimeUnit.SECONDS),
                ErrorCode.RESOURCE_NOT_FOUND);
          } catch (Exception failed) {
            throw new IllegalStateException(failed);
          } finally {
            pool.shutdownNow();
          }
        });
    assertThat(revoked(other.approvalId())).isFalse();
  }

  private ResultActions revoke(SelectionFixture s, long approvalId, long version) throws Exception {
    return postVersioned(
        coordinationUrl(s.coordinationId()) + "/access-revocations",
        "{\"approvalId\":"
            + approvalId
            + ",\"revokedAt\":\""
            + minutesAgo(1)
            + "\",\"revocationReason\":\"점유자 요청\"}",
        s.cookie(),
        version);
  }

  private boolean revoked(long approvalId) {
    return count(
            "SELECT count(*) FROM property_access_approval WHERE id = ? AND revoked_at IS NOT NULL",
            approvalId)
        == 1;
  }

  private void lockRow(String table, long id) {
    jdbcTemplate.queryForList(
        "SELECT id FROM " + table + " WHERE id = ? FOR NO KEY UPDATE", Long.class, id);
  }

  private <R> R during(Callable<?> hold, Callable<R> other) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<R> running =
          transaction.execute(
              held -> {
                quietly(hold);
                Future<R> submitted = pool.submit(other);
                awaitWaiting(1, List.of(submitted));
                return submitted;
              });
      return running.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private <R> List<R> queued(long coordinationId, List<Callable<R>> calls) throws Exception {
    var pool = Executors.newFixedThreadPool(calls.size());
    List<Future<R>> running = new ArrayList<>();
    try {
      transaction.executeWithoutResult(
          held -> {
            lockRow("visit_coordination", coordinationId);
            for (Callable<R> call : calls) {
              running.add(pool.submit(call));
              awaitWaiting(running.size(), running);
            }
          });
      List<R> results = new ArrayList<>();
      for (Future<R> each : running) {
        results.add(each.get(60, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  private <R> void awaitWaiting(int expected, List<Future<R>> running) {
    for (int i = 0; i < 100; i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      long waiting = count("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted");
      if (waiting >= expected || running.get(running.size() - 1).isDone()) {
        return;
      }
    }
    throw new IllegalStateException("잠금을 기다리는 처리를 찾지 못했습니다.");
  }

  private static void quietly(Callable<?> step) {
    try {
      step.call();
    } catch (Exception failed) {
      throw new IllegalStateException(failed);
    }
  }
}
