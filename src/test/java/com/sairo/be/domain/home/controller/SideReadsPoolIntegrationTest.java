package com.sairo.be.domain.home.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.home.repository.HomeSummaryRepository;
import com.sairo.be.domain.home.repository.HomeSummaryRepository.VisitKey;
import com.sairo.be.global.support.SideReads;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class SideReadsPoolIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private DataSource dataSource;
  @Autowired private SideReads reads;
  @Autowired private HomeSummaryRepository repository;

  @Test
  void 남은_연결이_하나면_추가_연결을_기다리지_않고_차례로_읽는다() throws Exception {
    Thread beside =
        reads.run(
            scope -> {
              var started = new CountDownLatch(1);
              Supplier<Thread> side =
                  scope.beside(
                      () -> {
                        started.countDown();
                        return Thread.currentThread();
                      });
              await(started);
              return side.get();
            });
    assertThat(beside).isNotSameAs(Thread.currentThread());

    List<Thread> threads =
        withOneConnection(
            () ->
                reads.run(
                    scope -> {
                      var first = scope.beside(() -> oneRow());
                      var second = scope.beside(() -> oneRow());
                      var pool = pool().getHikariPoolMXBean();
                      assertThat(pool.getThreadsAwaitingConnection()).isZero();
                      assertThat(pool.getActiveConnections())
                          .isEqualTo(pool().getMaximumPoolSize());
                      return List.of(first.get(), second.get());
                    }));
    assertThat(threads).containsOnly(Thread.currentThread());
  }

  @Test
  void 나란히_읽든_차례로_읽든_응답이_같고_다른_사무소_자료는_섞이지_않는다() throws Exception {
    SelectionFixture mine = visitToday();
    SelectionFixture other = visitToday();
    long office = mine.base().owner().office().getId();
    long otherOffice = other.base().owner().office().getId();
    assertThat(office).isNotEqualTo(otherOffice);

    for (String path :
        List.of(
            "/api/home?todayVisitLimit=20",
            "/api/home/calendar?date=" + today() + "&visitLimit=20&visitOffset=0")) {
      for (SelectionFixture fixture : List.of(mine, other)) {
        JsonNode together = ok(authedGet(path, fixture.cookie()));
        JsonNode inTurn = withOneConnection(() -> ok(authedGet(path, fixture.cookie())));
        assertThat(inTurn).isEqualTo(together);
        JsonNode visits =
            together.get(path.contains("calendar") ? "visits" : "todayScheduledVisits");
        assertThat(visits).hasSize(1);
        assertThat(visits.get(0).get("coordinationId").longValue())
            .isEqualTo(fixture.coordinationId());
      }
    }

    for (SelectionFixture fixture : List.of(mine, other)) {
      JsonNode together = ok(lastPage(fixture.cookie()));
      assertThat(withOneConnection(() -> ok(lastPage(fixture.cookie())))).isEqualTo(together);
      assertThat(together.get("items")).isNotEmpty();
      for (JsonNode item : together.get("items")) {
        assertThat(
                jdbcTemplate.queryForObject(
                    "SELECT office_id FROM property WHERE id = ?",
                    Long.class,
                    item.get("propertyId").longValue()))
            .isEqualTo(fixture.base().owner().office().getId());
      }
    }

    List<VisitKey> keys =
        repository.scheduledVisitKeys(
            office, null, at(today(), "00:00"), at(today().plusDays(1), "00:00"), 20);
    assertThat(keys).hasSize(1);
    assertThat(repository.propertyLabels(office, keys)).hasSize(1);
    assertThat(repository.customerNames(office, keys)).hasSize(1);
    assertThat(repository.propertyLabels(otherOffice, keys)).isEmpty();
    assertThat(repository.customerNames(otherOffice, keys)).isEmpty();
  }

  private SelectionFixture visitToday() throws Exception {
    SelectionFixture fixture = confirmed();
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        Timestamp.from(at(today(), "12:00")),
        Timestamp.from(at(today(), "12:30")),
        scheduledItem(fixture.coordinationId()));
    return fixture;
  }

  private MockHttpServletRequestBuilder lastPage(Cookie cookie) {
    return jsonPostAs("/api/properties/slice", "{\"criteria\":{},\"edge\":\"LAST\"}", cookie);
  }

  private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private Thread oneRow() {
    jdbcTemplate.queryForObject("SELECT 1", Integer.class);
    return Thread.currentThread();
  }

  private HikariDataSource pool() {
    try {
      return dataSource.unwrap(HikariDataSource.class);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private <T> T withOneConnection(Callable<T> work) throws Exception {
    Deque<Connection> held = new ArrayDeque<>();
    try {
      while (held.size() < pool().getMaximumPoolSize() - 1) {
        held.push(dataSource.getConnection());
      }
      return work.call();
    } finally {
      for (Connection connection : held) {
        connection.close();
      }
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
