package com.sairo.be.domain.ops.repository;

import com.sairo.be.domain.ops.repository.OfficeUsageRepository.StoredCounts;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class OfficeUsageStore {

  public record Measured(StoredCounts counts, Instant measuredAt) {}

  public static final String KEY = "sairo:office-usage:counts";

  private static final Duration KEEP = Duration.ofDays(30);
  private static final int FIELDS = 7;

  private final StringRedisTemplate redis;

  public OfficeUsageStore(StringRedisTemplate redis) {
    this.redis = redis;
  }

  public void save(long officeId, StoredCounts counts, Instant measuredAt) {
    redis
        .opsForHash()
        .put(
            KEY,
            Long.toString(officeId),
            String.join(
                ":",
                Long.toString(measuredAt.getEpochSecond()),
                Long.toString(counts.customers()),
                Long.toString(counts.archivedCustomers()),
                Long.toString(counts.properties()),
                Long.toString(counts.archivedProperties()),
                Long.toString(counts.tasks()),
                Long.toString(counts.contracts())));
    redis.expire(KEY, KEEP);
  }

  public Optional<Measured> find(long officeId) {
    return parse(redis.opsForHash().get(KEY, Long.toString(officeId)));
  }

  public Map<Long, Measured> all() {
    Map<Long, Measured> result = new HashMap<>();
    redis
        .opsForHash()
        .entries(KEY)
        .forEach(
            (officeId, value) ->
                parse(value)
                    .ifPresent(
                        measured -> result.put(Long.valueOf(officeId.toString()), measured)));
    return result;
  }

  public void keepOnly(Collection<Long> officeIds) {
    Set<Object> gone = new HashSet<>(redis.opsForHash().keys(KEY));
    gone.removeAll(officeIds.stream().map(String::valueOf).collect(Collectors.toSet()));
    if (!gone.isEmpty()) {
      redis.opsForHash().delete(KEY, gone.toArray());
    }
  }

  private static Optional<Measured> parse(Object value) {
    if (value == null) {
      return Optional.empty();
    }
    String[] parts = value.toString().split(":");
    if (parts.length < FIELDS) {
      return Optional.empty();
    }
    return Optional.of(
        new Measured(
            new StoredCounts(
                Long.parseLong(parts[1]),
                Long.parseLong(parts[2]),
                Long.parseLong(parts[3]),
                Long.parseLong(parts[4]),
                Long.parseLong(parts[5]),
                Long.parseLong(parts[6])),
            Instant.ofEpochSecond(Long.parseLong(parts[0]))));
  }
}
