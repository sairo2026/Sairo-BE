package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.PhoneVerificationRequirement;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ApproverOtpGateTest {

  private static ApproverOtpService service(String smsProvider) {
    return new ApproverOtpService(
        null,
        null,
        new PhoneVerificationRequirement(smsProvider),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  @Test
  void 문자_제공자가_none이면_승인자_인증번호_발송은_개인정보_동의_없이도_닫혀_있다() {
    for (String provider : new String[] {"none", "NONE", " none "}) {
      assertThatThrownBy(
              () ->
                  service(provider)
                      .send(JsonMapper.builder().build().readTree("{}"), null, "127.0.0.1"))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.SMS_UNAVAILABLE));
    }
  }

  @Test
  void 문자_제공자가_none이_아니면_발송_가능으로_판정한다() {
    assertThat(new PhoneVerificationRequirement("none").isRequired()).isFalse();
    for (String provider : new String[] {"aws", "solapi", ""}) {
      PhoneVerificationRequirement requirement = new PhoneVerificationRequirement(provider);
      assertThat(requirement.isRequired()).isTrue();
      assertThatCode(requirement::requireSmsAvailable).doesNotThrowAnyException();
    }
  }
}
