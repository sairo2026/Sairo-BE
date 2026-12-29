package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.support.RequestRateLimiter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class PropertyAddressCatalogTest {
  @TempDir Path directory;

  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final RequestRateLimiter rateLimiter = mock(RequestRateLimiter.class);

  @Test
  void 도로명과_관련_지번을_같은_건물의_기본_주소로_찾는다() throws SQLException {
    var catalog = catalog();
    var byRoad = catalog.search(17L, "한누리대로 1811");
    assertThat(byRoad.available()).isTrue();
    assertThat(byRoad.items())
        .singleElement()
        .isEqualTo(new PropertyAddressCatalog.Address("세종특별자치시 한누리대로 1811", "세종특별자치시 반곡동 899"));
    assertThat(catalog.search(17L, "한누리대로").items()).isEqualTo(byRoad.items());
    assertThat(catalog.search(17L, "반곡동 901").items())
        .containsExactly(
            new PropertyAddressCatalog.Address("세종특별자치시 한누리대로 1811", "세종특별자치시 반곡동 901"));
    assertThat(catalog.search(17L, "한누리대로 181").items()).isEmpty();
    assertThatThrownBy(() -> catalog.search(17L, "901")).isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> catalog.search(17L, "경 1")).isInstanceOf(BusinessException.class);
  }

  @Test
  void 도로명과_지번을_섞지_않고_본번과_부번의_위치를_지킨다() throws SQLException {
    var catalog = catalog();
    var lot12 = new PropertyAddressCatalog.Address("세종특별자치시 고운로 34", "세종특별자치시 고운동 12-34");
    var lot34 = new PropertyAddressCatalog.Address("세종특별자치시 고운로 12", "세종특별자치시 고운동 34-12");
    var primary12 = new PropertyAddressCatalog.Address("세종특별자치시 고운로 4", "세종특별자치시 고운동 12");
    var mountain = new PropertyAddressCatalog.Address("세종특별자치시 고운로 지하 12", "세종특별자치시 고운동 산12-34");
    assertThat(catalog.search(17L, "고운동 12-34").items()).containsExactly(lot12);
    assertThat(catalog.search(17L, "고운동 34-12").items()).containsExactly(lot34);
    assertThat(catalog.search(17L, "고운동 12").items()).containsExactly(primary12);
    assertThat(catalog.search(17L, "고운동 산 012 - 034").items()).containsExactly(mountain);
    assertThat(catalog.search(17L, "고운로 34").items()).containsExactly(lot12);
    assertThat(catalog.search(17L, "고운로 지하 12").items()).containsExactly(mountain);
    assertThat(catalog.search(17L, "고운동 4").items()).isEmpty();
    assertThat(catalog.search(17L, "고운동 고운로").items()).isEmpty();
  }

  @Test
  void 카탈로그가_없으면_수동_입력과_독립적으로_미제공을_돌려준다() {
    var catalog = new PropertyAddressCatalog("", redis, rateLimiter);
    assertThat(catalog.search(17L, "한누리대로 1811"))
        .isEqualTo(new PropertyAddressCatalog.Result(false, java.util.List.of()));
    verifyNoInteractions(redis, rateLimiter);
  }

  @Test
  void 한도_저장소가_끊기거나_자료_파일이_망가지면_오류_대신_미제공을_돌려준다() throws Exception {
    var unavailable = new PropertyAddressCatalog.Result(false, java.util.List.of());
    var catalog = catalog();
    when(redis.execute(any(RedisScript.class), anyList(), eq("60")))
        .thenThrow(new QueryTimeoutException("redis"))
        .thenReturn(1L);
    assertThat(catalog.search(17L, "한누리대로")).isEqualTo(unavailable);
    assertThat(catalog.search(17L, "한누리대로").available()).isTrue();
    Files.write(directory.resolve("catalog.sqlite"), new byte[8192]);
    for (int i = 0; i < 6; i++) {
      assertThat(catalog.search(17L, "한누리대로")).isEqualTo(unavailable);
    }
  }

  @Test
  void 조회가_450밀리초에_닿으면_실제로_끊고_없음이_아니라_덜_찾았다고_알린다() throws SQLException {
    catalog();
    Path file = directory.resolve("catalog.sqlite");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file);
        var stmt = db.createStatement()) {
      stmt.execute(
          """
          WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 30000)
          INSERT INTO address_fts
          SELECT 'x' || i, '세종특별자치시 느린로 77-1', '세종특별자치시 느린동 77-1' FROM n
          """);
    }
    for (long millis : new long[] {449, 450}) {
      var clock = new AtomicLong();
      var calls = new AtomicInteger();
      var catalog =
          new PropertyAddressCatalog(
              file.toString(),
              redis,
              rateLimiter,
              () -> {
                calls.incrementAndGet();
                return clock.getAndSet(Duration.ofMillis(millis).toNanos());
              });
      var result = catalog.search(17L, "느린동 77");
      assertThat(calls.get()).isGreaterThan(1);
      assertThat(result.items()).isEmpty();
      assertThat(result.available()).isEqualTo(millis < 450);
      assertThat(result.incomplete()).isEqualTo(millis >= 450);
    }
  }

  @Test
  void 스무_건을_넘거나_후보_상한에_닿으면_더_있을_수_있다고_알린다() throws SQLException {
    var catalog = catalog();
    try (var db =
            DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("catalog.sqlite"));
        var stmt = db.createStatement()) {
      stmt.execute(
          """
          WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 21)
          INSERT INTO address_fts SELECT 'many' || i, '세종특별자치시 많은로 ' || i, '세종특별자치시 많은동 ' || i
          FROM n
          """);
      stmt.execute(
          """
          WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 20)
          INSERT INTO address_fts SELECT 'exact' || i, '세종특별자치시 꼭로 ' || i, '세종특별자치시 꼭동 ' || i
          FROM n
          """);
      stmt.execute(
          """
          WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 120)
          INSERT INTO address_fts
          SELECT 'one', '세종특별자치시 한채로 1', '세종특별자치시 한채동 ' || i FROM n
          """);
      stmt.execute(
          "INSERT OR IGNORE INTO address SELECT building_id, road_address, jibun_address"
              + " FROM address_fts");
    }
    var many = catalog.search(17L, "많은로");
    assertThat(many.items()).hasSize(20);
    assertThat(many.available()).isTrue();
    assertThat(many.incomplete()).isTrue();
    var exact = catalog.search(17L, "꼭로");
    assertThat(exact.items()).hasSize(20);
    assertThat(exact.incomplete()).isFalse();
    var repeated = catalog.search(17L, "한채로");
    assertThat(repeated.items()).hasSize(1);
    assertThat(repeated.incomplete()).isTrue();
  }

  @Test
  void 회원별_검색_한도를_지킨다() throws SQLException {
    var catalog = catalog();
    when(redis.execute(any(RedisScript.class), anyList(), eq("60"))).thenReturn(61L);
    assertThatThrownBy(() -> catalog.search(17L, "한누리대로")).isInstanceOf(BusinessException.class);
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "SAIRO_OFFICIAL_ADDRESS_TEST_DATABASE", matches = ".+")
  void 행안부_공개본에서_도로명과_다중_관련_지번을_조회한다() {
    when(rateLimiter.bucketKey(any(), eq("17"))).thenReturn("synthetic-address-member");
    when(redis.execute(any(RedisScript.class), anyList(), eq("60"))).thenReturn(1L);
    var catalog =
        new PropertyAddressCatalog(
            System.getenv("SAIRO_OFFICIAL_ADDRESS_TEST_DATABASE"), redis, rateLimiter);
    var known = new PropertyAddressCatalog.Address("세종특별자치시 한누리대로 1811", "세종특별자치시 반곡동 899");
    assertThat(catalog.search(17L, "세종 한누리대로 1811").items()).containsExactly(known);
    assertThat(catalog.search(17L, "세종 반곡동 899").items()).contains(known).hasSizeGreaterThan(1);
    assertThat(catalog.search(17L, "세종 한누리대로 18119999").items()).isEmpty();
    assertThat(catalog.search(17L, "세종 시청대로 580").items())
        .containsExactly(
            new PropertyAddressCatalog.Address("세종특별자치시 시청대로 580", "세종특별자치시 반곡동 1035-1"));
  }

  private PropertyAddressCatalog catalog() throws SQLException {
    Path file = directory.resolve("catalog.sqlite");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file);
        var stmt = db.createStatement()) {
      stmt.execute("PRAGMA application_id=1396787538");
      stmt.execute("PRAGMA user_version=1");
      stmt.execute(
          "CREATE TABLE address (building_id TEXT PRIMARY KEY, road_address TEXT NOT NULL,"
              + " jibun_address TEXT)");
      stmt.execute(
          "CREATE VIRTUAL TABLE address_fts USING fts5(building_id UNINDEXED, road_address,"
              + " jibun_address)");
      stmt.execute(
          """
          INSERT INTO address_fts VALUES
            ('36110101200000200181100000', '세종특별자치시 한누리대로 1811', '세종특별자치시 반곡동 901'),
            ('36110101200000200181100000', '세종특별자치시 한누리대로 1811', '세종특별자치시 반곡동 899'),
            ('2', '세종특별자치시 고운로 34', '세종특별자치시 고운동 12-34'),
            ('3', '세종특별자치시 고운로 12', '세종특별자치시 고운동 34-12'),
            ('4', '세종특별자치시 고운로 4', '세종특별자치시 고운동 12'),
            ('5', '세종특별자치시 고운로 지하 12', '세종특별자치시 고운동 산12-34')
          """);
      stmt.execute(
          "INSERT INTO address SELECT building_id, road_address, jibun_address FROM address_fts"
              + " WHERE rowid > 1");
    }
    when(rateLimiter.bucketKey(any(), eq("17"))).thenReturn("synthetic-address-member");
    when(redis.execute(any(RedisScript.class), anyList(), eq("60"))).thenReturn(1L);
    return new PropertyAddressCatalog(file.toString(), redis, rateLimiter);
  }
}
