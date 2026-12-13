package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.billing.service.SystemJobFailure;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.ops.repository.OpsContentRepository;
import com.sairo.be.domain.ops.repository.OpsContentRepository.UpcomingTerms;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.support.TimeRules;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 약관 카탈로그에 시행 시각이 정해진 새 버전이 있으면 시행 14일 전에 한 번 알린다. 이용약관과 개인정보처리방침은 모든 회원 알림함에, 구독 구매 약관은 끝나지 않은 구독이
 * 있는 사무소 대표에게 남긴다. 14일보다 적게 남은 상태에서 처음 확인하면 바로 보내고, 같은 버전·시행일의 게시 시점 안내를 먼저 보냈으면 보내지 않는다.
 */
@Profile("!migrate")
@Service
public class TermsEffectiveNoticeService {

  public static final String JOB_NAME = "terms-effective-notice";
  static final String KEY_PREFIX = "terms-effective-notice:";
  static final Duration LEAD = Duration.ofDays(14);
  static final String PURCHASE_TERMS_CODE = "SUBSCRIPTION_PURCHASE";

  private final OpsContentRepository repository;
  private final NotificationPublisher publisher;
  private final SystemJobRunService jobRunService;

  public TermsEffectiveNoticeService(
      OpsContentRepository repository,
      NotificationPublisher publisher,
      SystemJobRunService jobRunService) {
    this.repository = repository;
    this.publisher = publisher;
    this.jobRunService = jobRunService;
  }

  public void sendDue(Instant now) {
    sendDue(now, false);
  }

  @Transactional
  public void sendTos12Due(Instant now) {
    sendDue(now, true);
  }

  private void sendDue(Instant now, boolean tos12Only) {
    for (UpcomingTerms terms : repository.upcomingTerms(now, now.plus(LEAD))) {
      boolean tos12 = "TOS".equals(terms.termsCode()) && "1.2".equals(terms.termsVersion());
      if (tos12 != tos12Only
          || (tos12
              && now.isBefore(terms.effectiveAt().minus(TermsCatalogService.TOS_12_NOTICE_LEAD)))) {
        continue;
      }
      String key = KEY_PREFIX + terms.termsCode() + ":" + terms.termsVersion();
      boolean completed =
          jobRunService.runOnce(
              JOB_NAME, null, key, terms.effectiveAt().minus(LEAD), () -> notifyOnce(terms, now));
      if (tos12 && !completed && jobRunService.statusOf(key).filter("FAILED"::equals).isPresent()) {
        throw new SystemJobFailure("TOS_12_NOTICE_FAILED");
      }
    }
  }

  private void notifyOnce(UpcomingTerms terms, Instant now) {
    if (PURCHASE_TERMS_CODE.equals(terms.termsCode())) {
      notify(terms);
      return;
    }
    String docKind = "TOS".equals(terms.termsCode()) ? "TERMS" : terms.termsCode();
    TermsNoticeEvent.sendOnce(
        jobRunService,
        TermsNoticeEvent.key(docKind, terms.termsVersion(), terms.effectiveAt()),
        now,
        () -> notify(terms));
  }

  private void notify(UpcomingTerms terms) {
    String message = message(terms);
    if (PURCHASE_TERMS_CODE.equals(terms.termsCode())) {
      for (Long officeId : repository.officeIdsWithOpenSubscription()) {
        publisher.publishToOwners(
            officeId,
            new Notice(
                officeId,
                null,
                "PLAN_CHANGED",
                message,
                "SUBSCRIPTION",
                null,
                eventCode(terms),
                subject(terms),
                message + NotificationPublisher.EMAIL_FOOTER));
      }
      return;
    }
    for (Long userId : repository.activeUserIds()) {
      publisher.publish(
          new Notice(
              null,
              userId,
              "TERMS_CHANGED",
              message,
              "NONE",
              null,
              eventCode(terms),
              subject(terms),
              message + NotificationPublisher.EMAIL_FOOTER));
    }
  }

  static String subject(UpcomingTerms terms) {
    String reconsent = terms.reconsentRequired() ? "변경에 따른 재동의 안내" : "변경 안내";
    return switch (terms.termsCode()) {
      case "TOS" -> "[사이로] 이용약관 " + reconsent;
      case "PRIVACY" -> "[사이로] 개인정보처리방침 변경 안내";
      default -> "[사이로] 구독·결제 약관 " + reconsent;
    };
  }

  static String eventCode(UpcomingTerms terms) {
    return switch (terms.termsCode()) {
      case "TOS" -> "TERMS_EFFECTIVE_TOS";
      case "PRIVACY" -> "TERMS_EFFECTIVE_PRIVACY";
      default -> "TERMS_EFFECTIVE_PURCHASE";
    };
  }

  static String message(UpcomingTerms terms) {
    String date = koreanDate(TimeRules.displayDate(terms.effectiveAt()));
    String summary = summary(terms);
    return switch (terms.termsCode()) {
      case "TOS" -> {
        String text = date + "부터 사이로 이용약관이 바뀝니다. 주요 변경 내용 " + summary + ".";
        if (terms.reconsentRequired()) {
          text +=
              " 시행 후 첫 로그인 때 변경 내용을 확인하고 동의해 주세요. 동의하지 않으면 서비스를 계속 이용할 수 없으며 이용을 멈추려면 회원 탈퇴를 할 수"
                  + " 있습니다.";
        }
        yield text;
      }
      case "PRIVACY" -> date + "부터 개인정보처리방침이 바뀝니다. 바뀌는 내용 " + summary + ".";
      default -> {
        String text = date + "부터 구독·결제 약관이 바뀝니다. 바뀌는 내용 " + summary + ".";
        if (terms.reconsentRequired()) {
          text += " 시행일부터 구독 화면에서 새 약관으로 구독 구매 동의를 다시 해 주세요. 동의가 없으면 다음 갱신 결제가 진행되지 않습니다.";
        } else {
          text += " 이미 받은 구독 구매 동의는 그대로 유지되며 다음 갱신 결제도 그대로 진행됩니다. 바뀐 약관은 구독 화면에서 확인할 수 있습니다.";
        }
        yield text;
      }
    };
  }

  private static String summary(UpcomingTerms terms) {
    String text = terms.changeSummary() == null ? "" : terms.changeSummary().strip();
    return text.endsWith(".") ? text.substring(0, text.length() - 1) : text;
  }

  private static String koreanDate(LocalDate date) {
    return date.getYear() + "년 " + date.getMonthValue() + "월 " + date.getDayOfMonth() + "일";
  }
}
