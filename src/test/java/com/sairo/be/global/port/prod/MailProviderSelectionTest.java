package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sairo.be.global.port.ApplicationMailFeedbackJournal;
import com.sairo.be.global.port.MailSender;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.sesv2.SesV2Client;

class MailProviderSelectionTest {

  @Configuration(proxyBeanMethods = false)
  static class FakeSesClient {
    @Bean
    SesV2Client sesV2Client() {
      return mock(SesV2Client.class);
    }
  }

  private ApplicationContextRunner runner(String... properties) {
    return new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("prod"))
        .withUserConfiguration(
            FakeSesClient.class,
            HtmlMailRenderer.class,
            SesMailSender.class,
            ResendMailSender.class,
            DeliveryProviderGuard.class)
        .withPropertyValues(properties);
  }

  @Test
  void ses를_고르면_Resend_키가_있어도_Resend_발송기는_만들지_않는다() {
    runner(
            "sairo.delivery.mail.provider=ses",
            "sairo.delivery.mail.from=noreply@example.test",
            "sairo.delivery.mail.ses-configuration-set=transactional-set",
            "sairo.delivery.mail.resend.api-key=key-present")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(MailSender.class);
              assertThat(context).hasSingleBean(SesMailSender.class);
              assertThat(context).doesNotHaveBean(ResendMailSender.class);
            });
  }

  @Test
  void 공급자를_정하지_않으면_ses가_기본이고_Resend_발송기는_없다() {
    runner(
            "sairo.delivery.mail.from=noreply@example.test",
            "sairo.delivery.mail.ses-configuration-set=transactional-set",
            "sairo.delivery.mail.resend.api-key=key-present")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(SesMailSender.class);
              assertThat(context).doesNotHaveBean(ResendMailSender.class);
            });
  }

  @Test
  void 서비스_메일_추적을_켜면_피드백_큐와_발송_기록_저장소가_모두_필요하다() {
    ApplicationContextRunner tracking =
        runner(
            "sairo.delivery.mail.from=noreply@example.test",
            "sairo.delivery.mail.ses-configuration-set=transactional-set",
            "sairo.delivery.mail.application-feedback.enabled=true");
    tracking.run(
        context ->
            assertThat(context.getStartupFailure())
                .hasRootCauseMessage("서비스 이메일 전달 추적에는 SES 피드백 큐가 필요합니다."));
    ApplicationContextRunner withQueue =
        tracking.withPropertyValues("sairo.delivery.mail.feedback.enabled=true");
    withQueue.run(
        context ->
            assertThat(context.getStartupFailure())
                .hasRootCauseMessage("서비스 이메일 전달 추적에는 발송 기록 저장소가 필요합니다."));
    withQueue
        .withBean(
            ApplicationMailFeedbackJournal.class, () -> mock(ApplicationMailFeedbackJournal.class))
        .run(context -> assertThat(context).hasSingleBean(SesMailSender.class));
  }

  @Test
  void resend를_고르면_Resend_발송기만_만들어진다() {
    runner(
            "sairo.delivery.mail.provider=resend",
            "sairo.delivery.mail.from=noreply@example.test",
            "sairo.delivery.mail.resend.api-key=key-present")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(MailSender.class);
              assertThat(context).hasSingleBean(ResendMailSender.class);
              assertThat(context).doesNotHaveBean(SesMailSender.class);
            });
  }

  @Test
  void ses인데_구성_세트가_비어_있으면_기동하지_않는다() {
    runner(
            "sairo.delivery.mail.provider=ses",
            "sairo.delivery.mail.from=noreply@example.test",
            "sairo.delivery.mail.ses-configuration-set=")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void ses인데_발신_주소가_비어_있으면_기동하지_않는다() {
    runner(
            "sairo.delivery.mail.provider=ses",
            "sairo.delivery.mail.from=",
            "sairo.delivery.mail.ses-configuration-set=transactional-set")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void resend인데_키가_없으면_기동하지_않고_Ses로_대체되지_않는다() {
    runner(
            "sairo.delivery.mail.provider=resend",
            "sairo.delivery.mail.from=noreply@example.test",
            "sairo.delivery.mail.resend.api-key=")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .hasRootCauseMessage("메일 공급자 resend에는 API 키가 필요합니다.");
            });
  }

  @Test
  void 알_수_없는_공급자는_기동하지_않는다() {
    runner(
            "sairo.delivery.mail.provider=other",
            "sairo.delivery.mail.from=noreply@example.test",
            "sairo.delivery.mail.ses-configuration-set=transactional-set")
        .run(context -> assertThat(context).hasFailed());
  }
}
