package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class WorkClaimConcurrencyIntegrationTest extends PropertyIntegrationTestBase {

  private record Team(
      TestData.Staff owner,
      TestData.Staff first,
      TestData.Staff second,
      long taskId,
      long version) {}

  private Team shared() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var first = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var second = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    String body =
        """
        {"title":"합성업무제목","memo":"합성비고","dueDate":"%s","participantMembershipIds":[%d,%d]}
        """
            .formatted(
                LocalDate.now().plusDays(2),
                first.membership().getId(),
                second.membership().getId());
    var result =
        mockMvc
            .perform(jsonPostAs("/api/tasks/shared", body, cookieOf(owner)))
            .andExpect(status().isCreated())
            .andReturn();
    JsonNode task = AuthFlowSupport.json(result).get("task");
    return new Team(
        owner, first, second, task.get("taskId").longValue(), task.get("version").longValue());
  }

  private MockHttpServletRequestBuilder claim(Team team, Cookie cookie, long version) {
    return jsonPostAs("/api/tasks/" + team.taskId() + "/claim", "", cookie)
        .header("If-Match", version)
        .header("Idempotency-Key", "claim-" + team.taskId() + "-" + version);
  }

  private MockHttpServletRequestBuilder assign(Team team, long to, long version) {
    String body =
        """
        {"toMembershipId":%d,"items":[{"targetType":"TASK","targetId":%d,"version":%d}]}
        """
            .formatted(to, team.taskId(), version);
    return jsonPostAs("/api/work/reassign", body, cookieOf(team.owner()));
  }

  private MockHttpServletRequestBuilder recall(Team team, Cookie cookie, long version) {
    String body =
        """
        {"items":[{"targetType":"TASK","targetId":%d,"version":%d}]}
        """
            .formatted(team.taskId(), version);
    return jsonPostAs("/api/work/recall", body, cookie);
  }

  private MockHttpServletRequestBuilder replace(Team team, Cookie actor, long next) {
    String body =
        """
        {"membershipIds":[%d,%d],"expectedMembershipIds":[%d,%d,%d]}
        """
            .formatted(
                team.owner().membership().getId(),
                next,
                team.owner().membership().getId(),
                team.first().membership().getId(),
                team.second().membership().getId());
    return jsonPutAs("/api/work/shares/TASK/" + team.taskId(), body, actor, null);
  }

  private List<Integer> race(
      MockHttpServletRequestBuilder left, MockHttpServletRequestBuilder right) throws Exception {
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var futures =
          List.of(left, right).stream()
              .map(
                  request ->
                      pool.submit(
                          () -> {
                            ready.countDown();
                            if (!start.await(15, TimeUnit.SECONDS)) {
                              throw new AssertionError("동시 요청 시작 대기 초과");
                            }
                            var response = mockMvc.perform(request).andReturn().getResponse();
                            assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                                .doesNotContain("합성업무제목", "합성비고");
                            return response.getStatus();
                          }))
              .toList();
      assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      return List.of(
          futures.getFirst().get(30, TimeUnit.SECONDS),
          futures.getLast().get(30, TimeUnit.SECONDS));
    } finally {
      start.countDown();
      pool.shutdownNow();
    }
  }

  private long events(Team team, String action) {
    return jdbcTemplate.queryForObject(
        """
        SELECT count(*) FROM work_assignment_event
         WHERE office_id = ? AND target_type = 'TASK' AND target_id = ? AND action = ?
        """,
        Long.class,
        team.owner().office().getId(),
        team.taskId(),
        action);
  }

  private void assertTask(Team team, long assignee, long version) {
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM task
                 WHERE office_id = ? AND id = ? AND assignee_membership_id = ? AND version = ?
                """,
                Long.class,
                team.owner().office().getId(),
                team.taskId(),
                assignee,
                version))
        .isOne();
  }

  @Test
  void 동시에_맡고_반납해도_한_명만_성공하고_재시도는_이력을_늘리지_않는다() throws Exception {
    Team team = shared();
    long version = team.version();
    Cookie first = cookieOf(team.first());
    Cookie second = cookieOf(team.second());
    Cookie owner = cookieOf(team.owner());
    var codes = race(claim(team, first, version), claim(team, second, version));
    assertThat(codes).containsExactlyInAnyOrder(200, 409);
    boolean won = codes.getFirst() == 200;
    Cookie winner = won ? first : second;
    Cookie loser = won ? second : first;
    long member = (won ? team.first() : team.second()).membership().getId();
    mockMvc.perform(claim(team, winner, version)).andExpect(status().isOk());
    assertTask(team, member, version + 1);
    assertThat(events(team, "CLAIM")).isOne();
    long remaining = (won ? team.second() : team.first()).membership().getId();
    assertError(mockMvc.perform(replace(team, owner, remaining)), ErrorCode.INVALID_TRANSITION);
    assertThat(events(team, "UNSHARE")).isZero();
    assertError(mockMvc.perform(recall(team, loser, version + 1)), ErrorCode.FORBIDDEN);
    assertThat(race(recall(team, winner, version + 1), recall(team, owner, version + 1)))
        .containsExactlyInAnyOrder(200, 409);
    assertThat(events(team, "RECALL")).isOne();
    assertTask(team, team.owner().membership().getId(), version + 2);
    mockMvc.perform(claim(team, loser, version + 2)).andExpect(status().isOk());
    assertThat(events(team, "CLAIM")).isEqualTo(2);
    var notices =
        jdbcTemplate.queryForList(
            """
            SELECT message FROM notification
             WHERE office_id = ? AND notification_type = 'ASSIGNEE_CHANGED'
            """,
            String.class,
            team.owner().office().getId());
    assertThat(notices)
        .isNotEmpty()
        .allSatisfy(message -> assertThat(message).doesNotContain("합성업무제목", "합성비고"));
  }

  @Test
  void 명시_배정과_선점은_한_건만_성공하고_재배정을_최신_버전으로도_덮을_수_없다() throws Exception {
    Team team = shared();
    long version = team.version();
    long first = team.first().membership().getId();
    long second = team.second().membership().getId();
    Cookie participant = cookieOf(team.first());
    var codes = race(assign(team, second, version), claim(team, participant, version));
    assertThat(codes).containsExactlyInAnyOrder(200, 409);
    assertThat(events(team, "ASSIGN") + events(team, "CLAIM")).isOne();
    boolean assigned = codes.getFirst() == 200;
    assertTask(team, assigned ? second : first, version + 1);
    long replacement = assigned ? first : second;
    mockMvc.perform(assign(team, replacement, version + 1)).andExpect(status().isOk());
    Cookie other = assigned ? cookieOf(team.second()) : participant;
    assertError(mockMvc.perform(claim(team, other, version + 2)), ErrorCode.INVALID_TRANSITION);
    assertTask(team, replacement, version + 2);
    assertThat(events(team, "ASSIGN") + events(team, "CLAIM")).isEqualTo(2);
  }

  @Test
  void 선점과_참여_해제가_겹치면_선점자를_지우거나_제외된_사람에게_배정하지_않는다() throws Exception {
    Team team = shared();
    long first = team.first().membership().getId();
    long second = team.second().membership().getId();
    Cookie owner = cookieOf(team.owner());
    Cookie participant = cookieOf(team.first());
    var codes = race(claim(team, participant, team.version()), replace(team, owner, second));
    if (codes.getFirst() == 200) {
      assertThat(codes.getLast()).isEqualTo(409);
      assertTask(team, first, team.version() + 1);
      assertThat(events(team, "UNSHARE")).isZero();
      mockMvc.perform(recall(team, participant, team.version() + 1)).andExpect(status().isOk());
      mockMvc.perform(replace(team, owner, second)).andExpect(status().isOk());
    } else {
      assertThat(codes).containsExactly(403, 200);
      assertTask(team, team.owner().membership().getId(), team.version());
      assertThat(events(team, "CLAIM")).isZero();
    }
    assertThat(events(team, "UNSHARE")).isOne();
    assertError(mockMvc.perform(replace(team, owner, first)), ErrorCode.VERSION_CONFLICT);
  }

  @Test
  void 비참여자가_스스로_공유를_추가하거나_제한된_소속과_다른_사무소에서_맡을_수_없다() throws Exception {
    Team team = shared();
    var outside = staffIn(team.owner().office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(team.owner().office(), OfficeMembershipRole.DEPUTY);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie member = cookieOf(outside);
    assertError(
        mockMvc.perform(replace(team, member, outside.membership().getId())), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(claim(team, member, team.version())), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(claim(team, cookieOf(deputy), team.version())), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(claim(team, cookieOf(other), team.version())),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(events(team, "CLAIM")).isZero();
    assertThat(events(team, "SHARE")).isEqualTo(3);
    assertTask(team, team.owner().membership().getId(), team.version());
  }
}
