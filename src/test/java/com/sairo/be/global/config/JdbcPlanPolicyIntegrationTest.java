package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.customer.service.CustomerQueryService;
import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.service.PropertyQueryService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class JdbcPlanPolicyIntegrationTest {

  private static final StaffPrincipal PRINCIPAL =
      new StaffPrincipal(1L, 1L, 1L, "시험", StaffRole.OWNER);

  @Autowired private JdbcClient jdbcClient;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private PropertyQueryService propertyQueryService;
  @Autowired private CustomerQueryService customerQueryService;

  private String planCacheMode() {
    return jdbcClient.sql("SHOW plan_cache_mode").query(String.class).single();
  }

  private String outside() {
    return transactionTemplate.execute(status -> planCacheMode());
  }

  private String ioConcurrency() {
    return jdbcClient.sql("SHOW effective_io_concurrency").query(String.class).single();
  }

  private String setting(String name) {
    return jdbcClient
        .sql("SELECT current_setting(:name)")
        .param("name", name)
        .query(String.class)
        .single();
  }

  private String ioConcurrencyOutside() {
    return transactionTemplate.execute(status -> ioConcurrency());
  }

  @Test
  void 매물_목록_조회는_해당_트랜잭션에서만_값에_맞는_계획을_쓴다() {
    for (String keyword : new String[] {null, "가"}) {
      var request =
          new PropertyListRequest(
              keyword, null, null, null, null, null, null, null, null, null, false, null, null,
              null, null, null, null);
      String inside =
          transactionTemplate.execute(
              status -> {
                propertyQueryService.list(PRINCIPAL, request, new PageQuery(0, 25));
                return planCacheMode();
              });
      assertThat(inside).isEqualTo("force_custom_plan");
      assertThat(outside()).isEqualTo("auto");
    }
  }

  @Test
  void 고객_목록_조회는_해당_트랜잭션에서만_값에_맞는_계획을_쓴다() {
    for (String keyword : new String[] {null, "가"}) {
      String inside =
          transactionTemplate.execute(
              status -> {
                customerQueryService.list(
                    PRINCIPAL, keyword, null, false, null, new PageQuery(0, 25));
                return planCacheMode();
              });
      assertThat(inside).isEqualTo("force_custom_plan");
      assertThat(outside()).isEqualTo("auto");
    }
  }

  @Test
  void 고객_정확_건수는_해당_트랜잭션에서만_비트맵_힙_선읽기를_늘린다() {
    String before = ioConcurrencyOutside();
    for (String keyword : new String[] {null, "가"}) {
      String inside =
          transactionTemplate.execute(
              status -> {
                customerQueryService.countForJob(
                    PRINCIPAL, keyword, null, false, "count-job:test", 20_000);
                return ioConcurrency();
              });
      assertThat(inside).isEqualTo("32");
      assertThat(ioConcurrencyOutside()).isEqualTo(before);
    }
  }

  @Test
  void 건수_작업은_해당_트랜잭션에서만_표지와_제한_시간을_설정한다() {
    String name = setting("application_name");
    String timeout = setting("statement_timeout");
    String inside =
        transactionTemplate.execute(
            status -> {
              customerQueryService.countForJob(
                  PRINCIPAL, "가", null, false, "count-job:test", 20_000);
              return setting("application_name") + "|" + setting("statement_timeout");
            });
    assertThat(inside).isEqualTo("count-job:test|20s");
    assertThat(setting("application_name")).isEqualTo(name);
    assertThat(setting("statement_timeout")).isEqualTo(timeout);
  }

  @Test
  void 매물_정확_건수는_해당_트랜잭션에서만_비트맵_힙_선읽기를_늘린다() {
    String before = ioConcurrencyOutside();
    for (String keyword : new String[] {null, "가"}) {
      var request =
          new PropertyListRequest(
              keyword, null, null, null, null, null, null, null, null, null, false, null, null,
              null, null, null, null);
      String inside =
          transactionTemplate.execute(
              status -> {
                propertyQueryService.countForJob(PRINCIPAL, request, "count-job:test", 20_000);
                return ioConcurrency();
              });
      assertThat(inside).isEqualTo("32");
      assertThat(ioConcurrencyOutside()).isEqualTo(before);
    }
  }

  @Test
  void 키워드가_없는_고객_목록_조회는_비트맵_힙_선읽기를_바꾸지_않는다() {
    String before = ioConcurrencyOutside();
    String inside =
        transactionTemplate.execute(
            status -> {
              customerQueryService.list(PRINCIPAL, null, null, false, null, new PageQuery(0, 25));
              return ioConcurrency();
            });
    assertThat(inside).isEqualTo(before);
  }

  @Test
  void 키워드가_있는_고객_목록_조회는_해당_트랜잭션에서만_비트맵_힙_선읽기를_늘린다() {
    String before = ioConcurrencyOutside();
    String inside =
        transactionTemplate.execute(
            status -> {
              customerQueryService.list(PRINCIPAL, "가", null, false, null, new PageQuery(0, 25));
              return ioConcurrency();
            });
    assertThat(inside).isEqualTo("32");
    assertThat(ioConcurrencyOutside()).isEqualTo(before);
  }

  @Test
  void 매물_목록_조회는_비트맵_힙_선읽기를_바꾸지_않는다() {
    String before = ioConcurrencyOutside();
    var request =
        new PropertyListRequest(
            "가", null, null, null, null, null, null, null, null, null, false, null, null, null,
            null, null, null);
    String inside =
        transactionTemplate.execute(
            status -> {
              propertyQueryService.list(PRINCIPAL, request, new PageQuery(0, 25));
              return ioConcurrency();
            });
    assertThat(inside).isEqualTo(before);
  }
}
