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
}
