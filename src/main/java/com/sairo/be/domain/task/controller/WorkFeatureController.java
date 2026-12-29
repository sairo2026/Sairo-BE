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

  private final boolean inquiryEnabled;
  private final boolean unclassifiedPropertyEnabled;
  private final boolean recordScopeSettingsEnabled;
  private final TaskKinds taskKinds;
  private final WorkHandoffSwitch handoff;
  private final RecordScope recordScope;

  public WorkFeatureController(
      @Value("${sairo.customer.inquiry-enabled:false}") boolean inquiryEnabled,
      @Value("${sairo.quick-record.unclassified-property-enabled:false}")
          boolean unclassifiedPropertyEnabled,
      @Value("${sairo.record-scope.settings-enabled:false}") boolean recordScopeSettingsEnabled,
      TaskKinds taskKinds,
      WorkHandoffSwitch handoff,
      RecordScope recordScope) {
    this.inquiryEnabled = inquiryEnabled;
    this.unclassifiedPropertyEnabled = unclassifiedPropertyEnabled;
    this.recordScopeSettingsEnabled = recordScopeSettingsEnabled;
    this.taskKinds = taskKinds;
    this.handoff = handoff;
    this.recordScope = recordScope;
  }

  @Operation(summary = "업무 기능 제공 여부", description = "true인 기능만 화면에 보인다. 권한은 각 API가 따로 검사한다.")
  @GetMapping("/api/work/features")
  public WorkFeaturesResponse features(@AuthenticationPrincipal StaffPrincipal principal) {
    return new WorkFeaturesResponse(
        true,
        true,
        true,
        true,
        true,
        true,
        true,
        handoff.enabled(),
        inquiryEnabled,
        recordScopeSettingsEnabled,
        unclassifiedPropertyEnabled,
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
        true,
        handoff.enabled(),
        handoff.enabled(),
        recordScope.narrowed(principal) ? "ASSIGNED_AND_SHARED" : "ALL");
  }
}
