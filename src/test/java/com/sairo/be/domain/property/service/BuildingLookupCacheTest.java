package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class BuildingLookupCacheTest {

  private final AtomicReference<Instant> now =
      new AtomicReference<>(Instant.parse("2026-12-27T00:00:00Z"));
  private final Clock clock =
      new Clock() {
        @Override
        public java.time.ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return now.get();
        }
      };

  @Test
  void 항목_수가_상한을_넘으면_가장_오래_쓰지_않은_항목부터_버린다() {
    var cache = new BuildingLookupCache(clock, 3, 100, 1000);
    cache.put("a", "1", Duration.ofHours(1));
    cache.put("b", "2", Duration.ofHours(1));
    cache.put("c", "3", Duration.ofHours(1));
    cache.get("a");
    cache.put("d", "4", Duration.ofHours(1));

    assertThat(cache.size()).isEqualTo(3);
    assertThat(cache.get("b")).isNull();
    assertThat(cache.get("a")).isEqualTo("1");
    assertThat(cache.get("d")).isEqualTo("4");
  }

  @Test
  void 항목당_크기_상한을_넘으면_쓰지_않고_기존_값도_건드리지_않는다() {
    var cache = new BuildingLookupCache(clock, 10, 5, 1000);
    assertThat(cache.put("a", "12345", Duration.ofHours(1))).isTrue();
    assertThat(cache.put("a", "123456", Duration.ofHours(1))).isFalse();

    assertThat(cache.get("a")).isEqualTo("12345");
    assertThat(cache.totalChars()).isEqualTo(5);
  }

  @Test
  void 전체_크기_상한을_넘으면_오래된_항목을_버려_전체_크기가_상한_안에_머문다() {
    var cache = new BuildingLookupCache(clock, 100, 10, 25);
    for (int i = 0; i < 10; i++) {
      cache.put("k" + i, "x".repeat(10), Duration.ofHours(1));
      assertThat(cache.totalChars()).isLessThanOrEqualTo(25);
    }

    assertThat(cache.size()).isEqualTo(2);
    assertThat(cache.get("k9")).isNotNull();
    assertThat(cache.get("k0")).isNull();
  }

  @Test
  void 같은_키를_다시_쓰면_크기를_다시_계산하고_만료된_항목은_읽히지_않는다() {
    var cache = new BuildingLookupCache(clock, 10, 100, 1000);
    cache.put("a", "12345", Duration.ofMinutes(5));
    cache.put("a", "123", Duration.ofMinutes(5));

    assertThat(cache.totalChars()).isEqualTo(3);
    assertThat(cache.size()).isEqualTo(1);

    now.set(now.get().plus(Duration.ofMinutes(5)));
    assertThat(cache.get("a")).isNull();
    assertThat(cache.size()).isZero();
    assertThat(cache.totalChars()).isZero();
  }

  @Test
  void 유효기간이_0_이하이면_쓰지_않는다() {
    var cache = new BuildingLookupCache(clock, 10, 100, 1000);

    assertThat(cache.put("a", "1", Duration.ZERO)).isFalse();
    assertThat(cache.size()).isZero();
  }
}
