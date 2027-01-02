package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.property.dto.response.BuildingLookup;
import com.sairo.be.domain.property.dto.response.BuildingLookup.AreaReason;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Candidate;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Candidates;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Register;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Status;
import com.sairo.be.domain.property.dto.response.BuildingLookup.UnitAreas;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Units;
import com.sairo.be.domain.property.service.BuildingRegisterClient.AreaRow;
import com.sairo.be.domain.property.service.BuildingRegisterClient.Page;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class PropertyBuildingLookupServiceTest {

  private static final String KEY = "4183031021" + "1" + "0066" + "0000" + "007779";
  private static final StaffPrincipal PRINCIPAL =
      new StaffPrincipal(1L, 17L, 5L, "직원", StaffRole.OWNER);

  private final BuildingAddressSearchClient searchClient = mock(BuildingAddressSearchClient.class);
  private final BuildingRegisterClient registerClient = mock(BuildingRegisterClient.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

  private final RequestRateLimiter rateLimiter = mock(RequestRateLimiter.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), ZoneOffset.UTC);
  private BuildingLookupCache cache = new BuildingLookupCache(clock);
  private final AtomicLong memberCount = new AtomicLong(1);
  private final AtomicLong officeCount = new AtomicLong(1);
  private final AtomicLong dailyCount = new AtomicLong(1);

  @BeforeEach
  @SuppressWarnings("unchecked")
  void wire() {
    when(rateLimiter.bucketKey(any(), anyString()))
        .thenAnswer(
            call ->
                "bucket-" + call.<RateLimitRule>getArgument(0).name() + "-" + call.getArgument(1));
    when(redis.execute(any(RedisScript.class), anyList(), anyString()))
        .thenAnswer(
            call -> {
              String key = (String) call.<List<String>>getArgument(1).get(0);
              if (key.contains(":daily:")) {
                return dailyCount.get();
              }
              return key.endsWith("-5") ? officeCount.get() : memberCount.get();
            });
  }

  private PropertyBuildingLookupService service(boolean enabled) {
    var settings =
        new BuildingLookupSettings(
            enabled,
            enabled ? "hubKeyFixture0123456789" : "",
            enabled ? "searchKeyFixture0123456" : "",
            "https://hub.example.test",
            "https://juso.example.test",
            2000,
            3000,
            8000,
            8000);
    return new PropertyBuildingLookupService(
        settings, searchClient, registerClient, redis, rateLimiter, clock, cache);
  }

  private static Candidates candidates() {
    return Candidates.ok(
        List.of(new Candidate(KEY, "경기도 가상군 가상로 912", "경기도 가상군 가상면 66", "가상빌딩")), 0, false);
  }

  @Test
  void 기능이_꺼져_있으면_Redis도_외부도_건드리지_않고_조회불가로_답한다() {
    var service = service(false);

    var search = service.search(PRINCIPAL, "가상로 912");
    var register = service.register(PRINCIPAL, KEY);
    var units = service.units(PRINCIPAL, KEY, null);
    var area = service.unitArea(PRINCIPAL, KEY, null, "101호", null);

    assertThat(search.available()).isFalse();
    assertThat(search.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(search.source()).isEqualTo("OFFICIAL");
    assertThat(register.available()).isFalse();
    assertThat(units.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(area.items()).isEmpty();
    verifyNoInteractions(redis, rateLimiter, searchClient, registerClient);
  }

  @Test
  void 검색어와_건물_식별값이_잘못되면_Redis와_외부를_건드리기_전에_400으로_막는다() {
    var service = service(true);

    for (String query :
        List.of("가", "1234", "가 ; DROP", "a".repeat(101), "<가나다>", "1 2 3 4 5 6 7 8 9 10 11 가나")) {
      assertThatThrownBy(() -> service.search(PRINCIPAL, query))
          .as(query)
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
    }
    assertThatThrownBy(
            () -> service.register(PRINCIPAL, "4183031021" + "2" + "0066" + "0000" + "007779"))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> service.units(PRINCIPAL, "123", null))
        .isInstanceOf(BusinessException.class);
    verifyNoInteractions(redis, searchClient, registerClient);
  }

  @Test
  void 성공_결과는_캐시에_쓰고_같은_검색은_캐시에서_답하며_캐시_키에_검색어가_없다() {
    var service = service(true);
    when(searchClient.search(any(), eq(0), any())).thenReturn(BuildingUpstream.ok(candidates()));

    var first = service.search(PRINCIPAL, "  서울  가상로 912 ");

    assertThat(first.status()).isEqualTo(Status.OK);
    assertThat(first.items()).hasSize(1);
    assertThat(cache.keys()).hasSize(1);
    String key = cache.keys().iterator().next();
    assertThat(key)
        .startsWith("sairo:building-lookup:search:")
        .doesNotContain("서울")
        .doesNotContain("가상");
    assertThat(cache.ttlOf(key)).isEqualTo(Duration.ofHours(6));
    var second = service.search(PRINCIPAL, "서울 가상로 912");

    assertThat(second).isEqualTo(first);
    verify(searchClient, times(1)).search(eq("서울 가상로 912"), eq(0), any());
  }

  @Test
  void 검색_페이지별로_성공과_빈_결과를_따로_캐시한다() {
    var service = service(true);
    var first = Candidates.ok(candidates().items(), 0, true);
    var last = Candidates.ok(candidates().items(), 1, false);
    when(searchClient.search(any(), eq(0), any())).thenReturn(BuildingUpstream.ok(first));
    when(searchClient.search(any(), eq(1), any())).thenReturn(BuildingUpstream.ok(last));
    when(searchClient.search(any(), eq(2), any())).thenReturn(BuildingUpstream.empty());
    for (int i = 0; i < 2; i++) {
      assertThat(service.search(PRINCIPAL, "가상로 912")).isEqualTo(first);
      assertThat(service.search(PRINCIPAL, "가상로 912", 1)).isEqualTo(last);
      var empty = service.search(PRINCIPAL, "가상로 912", 2);
      assertThat(empty.status()).isEqualTo(Status.NOT_FOUND);
      assertThat(empty.page()).isEqualTo(2);
      assertThat(empty.hasNext()).isFalse();
    }
    assertThat(cache.keys()).hasSize(3);
    for (int page = 0; page < 3; page++) {
      verify(searchClient, times(1)).search(eq("가상로 912"), eq(page), any());
    }
  }

  @Test
  void 정상_응답의_0건만_없음으로_30분_캐시하고_캐시된_없음은_외부를_다시_부르지_않는다() {
    var service = service(true);
    when(searchClient.search(any(), eq(0), any())).thenReturn(BuildingUpstream.empty());

    var result = service.search(PRINCIPAL, "가상로 912");

    assertThat(result.status()).isEqualTo(Status.NOT_FOUND);
    assertThat(result.available()).isTrue();
    String key = cache.keys().iterator().next();
    assertThat(cache.get(key)).isEqualTo("ABSENT");
    assertThat(cache.ttlOf(key)).isEqualTo(Duration.ofMinutes(30));
    assertThat(service.search(PRINCIPAL, "가상로 912").status()).isEqualTo(Status.NOT_FOUND);
    verify(searchClient, times(1)).search(any(), eq(0), any());
  }

  @Test
  void 외부_오류와_한도는_캐시하지_않고_없음으로_바꾸지도_않는다() {
    var service = service(true);
    when(searchClient.search(any(), eq(0), any()))
        .thenReturn(BuildingUpstream.unavailable())
        .thenReturn(BuildingUpstream.limited());

    var unavailable = service.search(PRINCIPAL, "가상로 912");
    var limited = service.search(PRINCIPAL, "가상로 912");

    assertThat(unavailable.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(unavailable.available()).isFalse();
    assertThat(limited.status()).isEqualTo(Status.RATE_LIMITED);
    assertThat(limited.available()).isFalse();
    assertThat(cache.size()).isZero();
  }

  @Test
  void 회원별_분당_30회와_사무소별_분당_120회를_넘으면_외부와_캐시_전에_429로_막는다() {
    var service = service(true);
    memberCount.set(31);

    assertThatThrownBy(() -> service.search(PRINCIPAL, "가상로 912"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED));

    memberCount.set(30);
    officeCount.set(121);
    assertThatThrownBy(() -> service.register(PRINCIPAL, KEY))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED));
    verifyNoInteractions(searchClient, registerClient);
    assertThat(cache.size()).isZero();
  }

  @Test
  void Redis_한도_확인이_실패하면_외부를_부르지_않고_조회불가로_답한다() {
    var service = service(true);
    when(redis.execute(any(RedisScript.class), anyList(), anyString()))
        .thenThrow(new QueryTimeoutException("redis down"));

    var result = service.search(PRINCIPAL, "가상로 912");

    assertThat(result.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    verifyNoInteractions(searchClient);
  }

  @Test
  void 캐시는_공용_Redis에_쓰지_않고_프로세스_안에만_둔다() {
    var service = service(true);
    when(searchClient.search(any(), eq(0), any())).thenReturn(BuildingUpstream.ok(candidates()));

    assertThat(service.search(PRINCIPAL, "가상로 912").status()).isEqualTo(Status.OK);
    assertThat(cache.size()).isEqualTo(1);
    verify(redis, never()).opsForValue();
  }

  @Test
  void 결과가_항목당_상한을_넘으면_캐시를_건너뛰고_응답은_정상이다() {
    cache = new BuildingLookupCache(clock, 10, 20, 1000);
    var service = service(true);
    when(searchClient.search(any(), eq(0), any())).thenReturn(BuildingUpstream.ok(candidates()));

    var result = service.search(PRINCIPAL, "가상로 912");

    assertThat(result.status()).isEqualTo(Status.OK);
    assertThat(result.items()).hasSize(1);
    assertThat(cache.size()).isZero();
    service.search(PRINCIPAL, "가상로 912");
    verify(searchClient, times(2)).search(any(), eq(0), any());
  }

  @Test
  void 캐시_항목_수_상한을_넘으면_가장_오래_쓰지_않은_항목부터_버리고_응답은_모두_정상이다() {
    cache = new BuildingLookupCache(clock, 2, 100_000, 1_000_000);
    var service = service(true);
    when(searchClient.search(any(), eq(0), any())).thenReturn(BuildingUpstream.ok(candidates()));

    for (String query : List.of("가상로 1", "가상로 2", "가상로 3", "가상로 4")) {
      assertThat(service.search(PRINCIPAL, query).status()).isEqualTo(Status.OK);
    }

    assertThat(cache.size()).isEqualTo(2);
  }

  @Test
  void 일일_외부_호출_한도를_넘으면_호출_허가가_거절되어_한도로_답한다() {
    var service = service(true);
    when(searchClient.search(any(), eq(0), any()))
        .thenAnswer(
            call -> {
              BooleanSupplier permit = call.getArgument(2);
              return permit.getAsBoolean()
                  ? BuildingUpstream.ok(candidates())
                  : BuildingUpstream.<Candidates>limited();
            });
    dailyCount.set(8001);

    var result = service.search(PRINCIPAL, "가상로 912");

    assertThat(result.status()).isEqualTo(Status.RATE_LIMITED);
    dailyCount.set(8000);
    assertThat(service.search(PRINCIPAL, "가상로 912").status()).isEqualTo(Status.OK);
  }

  @Test
  void 호_면적_조회는_행을_모아_전용면적과_평을_함께_돌려주고_공급면적은_값_없음이다() {
    var service = service(true);
    var rows =
        List.of(
            new AreaRow(
                "ledger-1",
                "가상아파트",
                "101동",
                "1001호",
                "10층",
                "1",
                "전유",
                "0",
                "주건축물",
                "공동주택",
                null,
                new BigDecimal("84.97"),
                null));
    when(registerClient.areas(any(), eq("101동"), eq("1001호"), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, true)));

    var result = service.unitArea(PRINCIPAL, KEY, "101동", " 1001호 ", null);

    assertThat(result.status()).isEqualTo(Status.OK);
    assertThat(result.source()).isEqualTo("OFFICIAL");
    var unit = result.items().get(0);
    assertThat(unit.exclusiveArea().sqm()).isEqualByComparingTo("84.97");
    assertThat(unit.exclusiveArea().pyeong()).isEqualByComparingTo("25.70");
    assertThat(unit.supplyArea().sqm()).isNull();
    String key = cache.keys().iterator().next();
    assertThat(cache.ttlOf(key)).isEqualTo(Duration.ofHours(12));
    assertThat(cache.get(key)).contains("OFFICIAL").doesNotContain("소유");
  }

  @Test
  void 호_목록을_다_읽었는데_동이나_호가_없으면_없음이_아니라_건물은_찾았다는_빈_목록을_짧게만_캐시한다() {
    var service = service(true);
    var rows =
        List.of(
            new AreaRow(
                "ledger-1",
                "가상건물",
                null,
                null,
                "1층",
                "2",
                "공용",
                "0",
                "주건축물",
                "창고",
                null,
                new BigDecimal("30"),
                null));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, true)));

    var result = service.units(PRINCIPAL, KEY, null);

    assertThat(result.status()).isEqualTo(Status.OK);
    assertThat(result.complete()).isTrue();
    assertThat(result.items()).isEmpty();
    assertThat(result.reason()).isEqualTo(PropertyBuildingLookupService.NO_MATCH_REASON);
    assertThat(cache.ttlOf(cache.keys().iterator().next())).isEqualTo(Duration.ofMinutes(5));
  }

  @Test
  void 호_면적을_다_읽었는데_그_동과_호가_없으면_없음이_아니라_건물은_찾았다는_빈_목록을_짧게만_캐시한다() {
    var service = service(true);
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(List.of(unitRow("102동", "1001호", "40")), true)));

    var result = service.unitArea(PRINCIPAL, KEY, "101동", "1001호", null);

    assertThat(result.status()).isEqualTo(Status.OK);
    assertThat(result.complete()).isTrue();
    assertThat(result.items()).isEmpty();
    assertThat(result.reason()).isEqualTo(PropertyBuildingLookupService.NO_MATCH_REASON);
    assertThat(cache.ttlOf(cache.keys().iterator().next())).isEqualTo(Duration.ofMinutes(5));
  }

  @Test
  void 동시_호출이_상한_6을_넘으면_일곱_번째는_기다리지_않고_429로_막는다() throws Exception {
    var service = service(true);
    var entered = new CountDownLatch(6);
    var release = new CountDownLatch(1);
    when(searchClient.search(any(), eq(0), any()))
        .thenAnswer(
            call -> {
              entered.countDown();
              release.await(10, TimeUnit.SECONDS);
              return BuildingUpstream.ok(candidates());
            });
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Future<Candidates>> running = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        String query = "가상로 " + (900 + i);
        running.add(pool.submit(() -> service.search(PRINCIPAL, query)));
      }
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

      assertThatThrownBy(() -> service.search(PRINCIPAL, "가상로 999"))
          .isInstanceOfSatisfying(
              BusinessException.class,
              ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED));

      release.countDown();
      for (Future<Candidates> future : running) {
        assertThat(future.get(10, TimeUnit.SECONDS).status()).isEqualTo(Status.OK);
      }
      assertThat(service.search(PRINCIPAL, "가상로 998").status()).isEqualTo(Status.OK);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void 처리_중_예상하지_못한_예외도_조회불가로_답하고_캐시에_쓰지_않는다() {
    var service = service(true);
    when(registerClient.titles(any(), any())).thenThrow(new IllegalStateException("fixture"));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenThrow(new IllegalArgumentException("fixture"));

    assertThat(service.register(PRINCIPAL, KEY).status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(service.units(PRINCIPAL, KEY, null).status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(service.unitArea(PRINCIPAL, KEY, null, "1001호", null).available()).isFalse();
    assertThat(cache.size()).isZero();
  }

  @Test
  void 캐시에_쓴_응답은_네_종류_모두_같은_값으로_다시_읽힌다() {
    var mapper = BuildingUpstreamHttp.MAPPER;
    var area = BuildingLookup.AreaValue.of(new BigDecimal("84.97"));
    var missing = BuildingLookup.AreaValue.missing(AreaReason.NOT_RECORDED, "없음");
    var candidates = candidates();
    var register =
        Register.ok(
            List.of(
                new BuildingLookup.Ledger(
                    "k",
                    "건물",
                    "101동",
                    "집합",
                    "MAIN",
                    "공동주택",
                    null,
                    "2009-03-20",
                    "도로",
                    "지번",
                    missing,
                    area,
                    "2026-11-05")),
            false);
    var units =
        Units.ok(
            List.of(new BuildingLookup.Unit("건물", "101동", "1001호", List.of("10층"))),
            List.of("101동"),
            false,
            "일부");
    var unitAreas =
        UnitAreas.ok(
            List.of(
                new BuildingLookup.UnitArea(
                    "건물",
                    "101동",
                    "1001호",
                    area,
                    missing,
                    List.of(
                        new BuildingLookup.AreaRow(
                            "10층",
                            "EXCLUSIVE",
                            "MAIN",
                            "공동주택",
                            null,
                            new BigDecimal("84.97"),
                            area.pyeong())),
                    "2026-11-05")),
            true);

    for (Object value : List.of(candidates, register, units, unitAreas)) {
      String json = mapper.writeValueAsString(value);
      assertThat(mapper.readValue(json, value.getClass())).isEqualTo(value);
    }
    assertThat(mapper.writeValueAsString(area)).contains("25.70");
    var restored = mapper.readValue(mapper.writeValueAsString(unitAreas), UnitAreas.class);
    assertThat(restored.items().get(0).exclusiveArea().pyeong().toPlainString()).isEqualTo("25.70");
    assertThat(restored.items().get(0).rows().get(0).pyeong().scale()).isEqualTo(2);
  }

  @Test
  void 호_면적은_일부만_읽은_페이지로_합산하지_않고_조회불가로_답하며_캐시하지_않는다() {
    var service = service(true);
    var rows =
        List.of(
            new AreaRow(
                "ledger-1",
                "가상아파트",
                "101동",
                "1001호",
                "10층",
                "1",
                "전유",
                "0",
                "주건축물",
                "공동주택",
                null,
                new BigDecimal("40"),
                null));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, false)));

    var result = service.unitArea(PRINCIPAL, KEY, "101동", "1001호", null);

    assertThat(result.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(result.items()).isEmpty();
    assertThat(cache.size()).isZero();
  }

  @Test
  void 캐시_키는_입력_조합이_달라지면_같아질_수_없다() {
    assertThat(PropertyBuildingLookupService.digest("a|b", "c", null))
        .isNotEqualTo(PropertyBuildingLookupService.digest("a", "b|c", null));
    assertThat(PropertyBuildingLookupService.digest("ab", "c", null))
        .isNotEqualTo(PropertyBuildingLookupService.digest("a", "bc", null));
    assertThat(PropertyBuildingLookupService.digest("a", null, "b"))
        .isNotEqualTo(PropertyBuildingLookupService.digest("a", "b", null));
    assertThat(PropertyBuildingLookupService.digest(null, "null"))
        .isNotEqualTo(PropertyBuildingLookupService.digest("null", null));
    assertThat(PropertyBuildingLookupService.digest("a|b", "c", null))
        .isEqualTo(PropertyBuildingLookupService.digest("a|b", "c", null));
  }

  private static AreaRow unitRow(String dong, String unit, String area) {
    return new AreaRow(
        "ledger-1",
        "가상아파트",
        dong,
        unit,
        "10층",
        "1",
        "전유",
        "0",
        "주건축물",
        "공동주택",
        null,
        area == null ? null : new BigDecimal(area),
        null);
  }

  @Test
  void 호_목록은_일부만_읽었는데_맞는_호가_없으면_없음이_아니라_조회불가이고_캐시하지_않는다() {
    var service = service(true);
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(
            BuildingUpstream.ok(new Page<>(List.of(unitRow("102동", "1001호", "40")), false)));

    var result = service.units(PRINCIPAL, KEY, "101동");

    assertThat(result.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(cache.size()).isZero();
  }

  @Test
  void 호_목록은_일부만_읽었어도_찾은_호는_불완전_표시로_돌려주되_캐시하지_않는다() {
    var service = service(true);
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(
            BuildingUpstream.ok(new Page<>(List.of(unitRow("101동", "1001호", "40")), false)));

    var result = service.units(PRINCIPAL, KEY, "101동");

    assertThat(result.status()).isEqualTo(Status.OK);
    assertThat(result.complete()).isFalse();
    assertThat(result.items()).hasSize(1);
    assertThat(cache.size()).isZero();
  }

  @Test
  void 호_면적은_주건축물_전유_행의_면적이_없으면_부분합을_내지_않고_조회불가이며_캐시하지_않는다() {
    var service = service(true);
    var rows = List.of(unitRow("101동", "1001호", "40"), unitRow("101동", "1001호", null));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, true)));

    var result = service.unitArea(PRINCIPAL, KEY, "101동", "1001호", null);

    assertThat(result.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(result.items()).isEmpty();
    assertThat(cache.size()).isZero();
  }

  @Test
  void 호_면적은_주건축물_전유_행_일부가_0이면_부분합을_내지_않고_조회불가이며_캐시하지_않는다() {
    var service = service(true);
    var rows = List.of(unitRow("101동", "1001호", "40"), unitRow("101동", "1001호", "0"));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, true)));

    var result = service.unitArea(PRINCIPAL, KEY, "101동", "1001호", null);

    assertThat(result.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(result.items()).isEmpty();
    assertThat(cache.size()).isZero();
  }

  @Test
  void 호_면적은_요청한_동을_견줄_수_없는_전유_행이_있으면_부분합을_내지_않고_조회불가이며_캐시하지_않는다() {
    var service = service(true);
    var rows = List.of(unitRow("101동", "1001호", "40"), unitRow(null, "1001호", "30"));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, true)));

    var result = service.unitArea(PRINCIPAL, KEY, "101동", "1001호", null);

    assertThat(result.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(result.items()).isEmpty();
    assertThat(cache.size()).isZero();
  }

  @Test
  void 호_목록은_요청한_동을_견줄_수_없는_행이_있으면_조회불가이며_캐시하지_않는다() {
    var service = service(true);
    var rows = List.of(unitRow("101동", "1001호", "40"), unitRow(null, "1002호", "30"));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, true)));

    var result = service.units(PRINCIPAL, KEY, "101동");

    assertThat(result.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(cache.size()).isZero();
  }

  @Test
  void 호_면적은_동_조건이_없어도_같은_호의_동_이름이_일부만_빠지면_조회불가이고_캐시하지_않는다() {
    var service = service(true);
    var rows = List.of(unitRow("101동", "1001호", "40"), unitRow(null, "1001호", "30"));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, true)));

    var result = service.unitArea(PRINCIPAL, KEY, null, "1001호", null);

    assertThat(result.status()).isEqualTo(Status.LOOKUP_UNAVAILABLE);
    assertThat(result.items()).isEmpty();
    assertThat(cache.size()).isZero();
  }
}
