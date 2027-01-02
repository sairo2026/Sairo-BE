package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.repository.OfficeUsageStore;
import com.sairo.be.domain.ops.service.OfficeUsageScanService;
import com.sairo.be.domain.ops.service.OfficeUsageScheduler;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

@IntegrationTest
class OpsOfficeUsageClosedIntegrationTest extends OpsConsoleTestBase {

  @Autowired private OfficeUsageScanService scanService;
  @Autowired private ObjectProvider<OfficeUsageScheduler> scheduler;
  @Autowired private StringRedisTemplate redis;

  @Test
  void 기본_설정은_조회를_닫고_아무것도_세지_않는다() throws Exception {
    long office = staff(OfficeMembershipRole.OWNER).office().getId();
    Cookie ops = sessionOf(operator("운영", OperatorRole.OPS));

    assertError(
        mockMvc.perform(get("/api/ops/office-usage").cookie(ops)), ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(get("/api/ops/office-usage/" + office).cookie(ops)),
        ErrorCode.FEATURE_NOT_OPEN);

    assertThat(scanService.runScheduled()).isFalse();
    assertThat(scheduler.getIfAvailable()).isNull();
    assertThat(count("SELECT count(*) FROM system_job_run")).isZero();
    assertThat(redis.hasKey(OfficeUsageStore.KEY)).isFalse();
  }
}
