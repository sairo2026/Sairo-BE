package com.sairo.be.domain.task.controller;

import com.sairo.be.domain.task.dto.response.WorkFeaturesResponse;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.TaskKinds;
import com.sairo.be.global.support.WorkHandoffSwitch;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "WORK", description = "업무 기능 제공 여부")
public class WorkFeatureController {

  private final boolean quickRecordEnabled;
  private final boolean unclassifiedPropertyEnabled;
  private final boolean inquiryEnabled;
  private final boolean taskCreateRetry;
  private final TaskKinds taskKinds;
  private final boolean recordScopeSettingsEnabled;
  private final RecordScope recordScope;
  private final WorkHandoffSwitch handoff;

  public WorkFeatureController(
      @Value("${sairo.quick-record.enabled:false}") boolean quickRecordEnabled,
      @Value("${sairo.quick-record.unclassified-property-enabled:false}")
          boolean unclassifiedPropertyEnabled,
      @Value("${sairo.customer.inquiry-enabled:false}") boolean inquiryEnabled,
      @Value("${sairo.task.create-retry-enabled:false}") boolean taskCreateRetry,
      TaskKinds taskKinds,
      @Value("${sairo.record-scope.settings-enabled:false}") boolean recordScopeSettingsEnabled,
      RecordScope recordScope,
      WorkHandoffSwitch handoff) {
    this.quickRecordEnabled = quickRecordEnabled;
    this.unclassifiedPropertyEnabled = unclassifiedPropertyEnabled;
    this.inquiryEnabled = inquiryEnabled;
    this.taskCreateRetry = taskCreateRetry;
    this.taskKinds = taskKinds;
    this.recordScopeSettingsEnabled = recordScopeSettingsEnabled;
    this.recordScope = recordScope;
    this.handoff = handoff;
  }

  @Operation(summary = "업무 기능 제공 여부", description = "true인 기능만 화면에 보인다. 권한은 각 API가 따로 검사한다.")
  @GetMapping("/api/work/features")
  public WorkFeaturesResponse features(@AuthenticationPrincipal StaffPrincipal principal) {
    return new WorkFeaturesResponse(
        quickRecordEnabled,
        true,
        true,
        true,
        true,
        true,
        true,
        handoff.enabled(),
        inquiryEnabled,
        recordScopeSettingsEnabled,
        quickRecordEnabled && unclassifiedPropertyEnabled,
        false,
        true,
        true,
        true,
        false,
        true,
        true,
        false,
        false,
        false,
        false,
        false,
        true,
        false,
        true,
        true,
        taskKinds.siteVisitEnabled(),
        true,
        false,
        handoff.enabled(),
        taskCreateRetry,
        recordScope.narrowed(principal) ? "ASSIGNED_AND_SHARED" : "ALL");
  }
}
