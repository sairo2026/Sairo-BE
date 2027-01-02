package com.sairo.be;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

  @Bean
  @ServiceConnection
  PostgreSQLContainer postgresContainer() {
    return new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
        .withCommand(
            "postgres",
            "-c",
            "fsync=off",
            "-c",
            "plan_cache_mode=" + System.getenv().getOrDefault("PLAN_MODE", "auto"))
        .withCreateContainerCmdModifier(
            command -> command.getHostConfig().withNanoCPUs(2_000_000_000L));
  }

  @Bean
  @ServiceConnection(name = "redis")
  GenericContainer<?> redisContainer() {
    return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
        .withCommand("redis-server", "--save", "", "--appendonly", "no")
        .withExposedPorts(6379);
  }
}
