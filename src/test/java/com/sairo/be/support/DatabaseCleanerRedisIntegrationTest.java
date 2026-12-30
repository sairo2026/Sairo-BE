package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

@IntegrationTest
class DatabaseCleanerRedisIntegrationTest {

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private StringRedisTemplate redisTemplate;

  private String setting(String name) {
    return redisTemplate.execute(
        (RedisCallback<String>)
            connection -> connection.serverCommands().getConfig(name).getProperty(name));
  }

  @Test
  void 시험_준비로_Redis를_비워도_디스크에_저장하지_않는다() {
    redisTemplate.opsForValue().set("probe", "1");

    new DatabaseCleaner(jdbcTemplate, redisTemplate).clean();

    assertThat(redisTemplate.hasKey("probe")).isFalse();
    assertThat(setting("save")).isEmpty();
    assertThat(setting("appendonly")).isEqualTo("no");
  }
}
