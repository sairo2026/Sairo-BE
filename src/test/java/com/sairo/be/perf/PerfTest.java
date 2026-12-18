package com.sairo.be.perf;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.Tag;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

@Documented
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Tag("perf")
@Import(SqlRecordingConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestPropertySource(
    properties = {
      "sairo.integrations.kakao-oauth=stub",
      "kakao.admin-key=test-admin-key",
      "kakao.app-id=1234567",
      "sairo.migration.import-executor=${PERF_IMPORT_EXECUTOR:sync}",
      "sairo.support.scan-dispatch=manual",
      "server.address=127.0.0.1",
      "spring.datasource.hikari.maximum-pool-size=${PERF_HIKARI_MAX_POOL_SIZE:12}",
      "spring.datasource.hikari.minimum-idle=${PERF_HIKARI_MIN_IDLE:${PERF_HIKARI_MAX_POOL_SIZE:12}}"
    })
public @interface PerfTest {}
