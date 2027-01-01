package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ImportLargeUploadPolicyTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(ImportSessionPolicy.class, ImportLargeUploadPolicy.class);

  @Test
  void 아무_설정이_없으면_큰_파일_올리기는_꺼져_있다() {
    expect(false);
  }

  @Test
  void 묶음만_켜면_큰_파일_올리기는_꺼져_있다() {
    expect(false, "sairo.migration.sessions-enabled=true");
  }

  @Test
  void 큰_파일_올리기만_켜도_묶음이_꺼져_있으면_꺼져_있다() {
    expect(false, "sairo.import.large-upload-enabled=true");
  }

  @Test
  void 둘_다_켜야_큰_파일_올리기가_켜진다() {
    expect(true, "sairo.migration.sessions-enabled=true", "sairo.import.large-upload-enabled=true");
  }

  private void expect(boolean enabled, String... properties) {
    runner
        .withPropertyValues(properties)
        .run(
            context -> {
              ImportLargeUploadPolicy policy = context.getBean(ImportLargeUploadPolicy.class);
              assertThat(policy.enabled()).isEqualTo(enabled);
              assertThat(policy.describe() != null).isEqualTo(enabled);
            });
  }

  private static final String[] ON = {
    "sairo.migration.sessions-enabled=true", "sairo.import.large-upload-enabled=true"
  };

  @Test
  void 한도는_설정으로_바꾸고_없으면_50MB다() {
    runner
        .withPropertyValues(ON)
        .run(
            context -> {
              ImportLargeUploadPolicy policy = context.getBean(ImportLargeUploadPolicy.class);
              assertThat(policy.describe().maxBytes()).isEqualTo(50L * 1024 * 1024);
              assertThat(policy.maxBytes("csv")).isEqualTo(50L * 1024 * 1024);
              assertThat(policy.maxBytes("xls")).isEqualTo(20L * 1024 * 1024);
            });
    runner
        .withPropertyValues(ON)
        .withPropertyValues(
            "sairo.import.large-upload-max-bytes=10485760", "sairo.import.xls-chunks-enabled=true")
        .run(
            context -> {
              ImportLargeUploadPolicy policy = context.getBean(ImportLargeUploadPolicy.class);
              assertThat(policy.describe().maxBytes()).isEqualTo(10_485_760);
              assertThat(policy.describe().xlsMaxBytes()).isEqualTo(10_485_760);
              assertThat(policy.maxBytes("xlsx")).isEqualTo(10_485_760);
            });
  }

  @Test
  void 쓸_수_없는_한도이면_서버를_켜지_않는다() {
    for (String value : new String[] {"0", "-1", "209715201"}) {
      runner
          .withPropertyValues("sairo.import.large-upload-max-bytes=" + value)
          .run(context -> assertThat(context).hasFailed());
    }
  }
}
