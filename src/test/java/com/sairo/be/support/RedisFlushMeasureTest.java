package com.sairo.be.support;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

class RedisFlushMeasureTest {

  private static final int FLUSHES = 300;

  private static String measure(boolean snapshots, int writers) throws Exception {
    var redis =
        new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);
    if (!snapshots) {
      redis.withCommand("redis-server", "--save", "", "--appendonly", "no");
    }
    try (redis) {
      redis.start();
      var uri = RedisURI.create("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
      uri.setTimeout(Duration.ofSeconds(120));
      var client = RedisClient.create(uri);
      Thread load =
          new Thread(
              () -> {
                try {
                  redis.execInContainer(
                      "sh",
                      "-c",
                      "end=$(( $(date +%s) + 40 )); i=0; while [ $i -lt "
                          + writers
                          + " ]; do i=$((i+1)); (while [ $(date +%s) -lt $end ]; do dd"
                          + " if=/dev/zero of=/data/load$i bs=1M count=256 conv=fsync"
                          + " 2>/dev/null; done) & done; wait");
                } catch (Exception ignored) {
                  Thread.currentThread().interrupt();
                }
              });
      try (var connection = client.connect()) {
        var commands = connection.sync();
        String policy = commands.configGet("save").toString();
        if (writers > 0) {
          load.start();
          Thread.sleep(3_000);
        }
        List<Long> micros = new ArrayList<>();
        long deadline = System.nanoTime() + 35_000_000_000L;
        for (int i = 0; i < FLUSHES && System.nanoTime() < deadline; i++) {
          commands.set("probe", "1");
          long start = System.nanoTime();
          commands.flushall();
          micros.add((System.nanoTime() - start) / 1_000);
        }
        micros.sort(null);
        String saves =
            commands
                .info("persistence")
                .lines()
                .filter(line -> line.startsWith("rdb_saves"))
                .toList()
                .toString();
        return "snapshots=%s writers=%d %s flushes=%d %s median=%dus p99=%dus max=%dus"
            .formatted(
                snapshots,
                writers,
                policy,
                micros.size(),
                saves,
                micros.get(micros.size() / 2),
                micros.get(micros.size() * 99 / 100),
                micros.getLast());
      } finally {
        load.join();
        client.shutdown();
      }
    }
  }

  @Test
  void report() throws Exception {
    List<String> lines = new ArrayList<>();
    for (int writers : new int[] {0, 4, 16}) {
      lines.add(measure(true, writers));
      lines.add(measure(false, writers));
    }
    throw new AssertionError("\n" + String.join("\n", lines));
  }
}
