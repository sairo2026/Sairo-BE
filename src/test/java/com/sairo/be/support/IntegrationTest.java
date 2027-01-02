package com.sairo.be.support;

import com.sairo.be.TestcontainersConfiguration;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

@Documented
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Import({TestcontainersConfiguration.class, SecurityProbeController.class})
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(
    properties = {
      "sairo.integrations.kakao-oauth=stub",
      "sairo.launch.member-signup=true",
      "sairo.launch.office-admission=true",
      "sairo.launch.customer-intake=true",
      "sairo.launch.customer-email-verification=true",
      "kakao.admin-key=test-admin-key",
      "kakao.app-id=1234567",
      "sairo.migration.import-executor=sync",
      "sairo.billing.held-order-release-enabled=true",
      "sairo.billing.held-auto-charge-release-enabled=true",
      "sairo.migration.new-fields-enabled=true",
      "sairo.migration.sessions-enabled=true",
      "sairo.import.large-upload-enabled=true",
      "sairo.import.activation-undo-enabled=true",
      "sairo.support.scan-dispatch=manual",
      "sairo.auth.background-dispatch=sync",
      "sairo.auth.login-failure-floor=0ms",
      "sairo.count-job.office-interval-seconds=0",
      "sairo.customer.inquiry-enabled=true",
      "sairo.quick-record.enabled=true",
      "sairo.quick-record.unclassified-property-enabled=true",
      "sairo.task.site-visit-kind-enabled=true"
    })
public @interface IntegrationTest {}
