package com.sairo.be.domain.ops.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.LockWaits;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

abstract class DeletionRecordLossTestBase extends OpsConsoleTestBase {

  static final String QUEUE = "/api/ops/deletion-queue/";

  @MockitoSpyBean InMemoryObjectStorage storage;

  Operator operator;
  Cookie cookie;
  long userId;
  long queueId;
  String exportKey;

  @BeforeEach
  void prepareWithdrawnMember() {
    operator = operator("파기담당", OperatorRole.PRIVACY);
    cookie = sessionOf(operator);
    stepUp(cookie);
    TestData.Staff owner = staff(OfficeMembershipRole.OWNER);
    userId = owner.user().getId();
    verifyEmail(userId);
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        userId);
    exportKey = "exports/record-loss-" + System.nanoTime() + ".zip";
    storage.put(exportKey, new byte[] {1, 2, 3}, "application/zip");
    jdbcTemplate.update(
        "INSERT INTO export_job (office_id, created_by_membership_id, scope, status,"
            + " file_object_key, file_expires_at) VALUES (?, ?, 'FULL', 'COMPLETED', ?, now() +"
            + " interval '1 day')",
        owner.office().getId(),
        owner.membership().getId(),
        exportKey);
    queueId =
        jdbcTemplate.queryForObject(
            "INSERT INTO deletion_queue (target_type, target_id, reason, scheduled_at) VALUES"
                + " ('MEMBER', ?, '회원 탈퇴', now() - interval '1 minute') RETURNING id",
            Long.class,
            userId);
  }

  void executeAndLoseRecordConnection() throws Exception {
    doAnswer(
            call -> {
              CompletableFuture.runAsync(this::disconnectRecorder).join();
              return call.callRealMethod();
            })
        .when(storage)
        .delete(anyString());
    post(QUEUE + queueId + "/execute", "", cookie).andExpect(status().is5xxServerError());
    assertThat(personalDataLeft()).isFalse();
  }

  void disconnectRecorder() {
    List<Boolean> terminated =
        jdbcTemplate.queryForList(
            "SELECT pg_terminate_backend(pid, 5000) FROM pg_locks WHERE locktype = 'advisory' AND"
                + " granted AND "
                + LockWaits.ADVISORY_KEY,
            Boolean.class,
            "deletion-hold-scope");
    assertThat(terminated).containsExactly(true);
  }

  boolean personalDataLeft() {
    return count("SELECT count(*) FROM app_user WHERE id = ? AND email IS NOT NULL", userId) > 0;
  }

  long queueAudits() {
    return count(
        "SELECT count(*) FROM ops_audit_log WHERE target_type = 'DELETION_QUEUE' AND target_id = ?"
            + " AND operator_account_id = ?",
        queueId,
        operator.id());
  }
}
