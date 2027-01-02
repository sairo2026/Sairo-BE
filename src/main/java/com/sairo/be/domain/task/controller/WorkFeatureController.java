package com.sairo.be.domain.task.controller;

import com.sairo.be.domain.task.dto.response.WorkFeaturesResponse;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.TaskKinds;
import com.sairo.be.global.support.WorkEditPolicy;
import com.sairo.be.global.support.WorkHandoffSwitch;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "WORK", description = "업무 기능 제공 여부")
public class WorkFeatureController {

  private final WorkFeaturesResponse features;

  public WorkFeatureController(
      TaskKinds taskKinds, WorkEditPolicy editPolicy, WorkHandoffSwitch handoff) {
    this.features =
        new WorkFeaturesResponse(
            false,
            true,
            true,
            true,
            true,
            true,
            handoff.enabled(),
            handoff.enabled(),
            false,
            false,
            false,
            true,
            true,
            true,
            true,
            true,
            true,
            true,
            true,
            true,
            true,
            taskKinds.siteVisitEnabled(),
            true,
            false,
            handoff.enabled(),
            false,
            editPolicy.assignedOnly(),
            "ALL");
  }

  @Operation(summary = "업무 기능 제공 여부", description = "true인 기능만 화면에 보인다. 권한은 각 API가 따로 검사한다.")
  @GetMapping("/api/work/features")
  public WorkFeaturesResponse features() {
    return features;
  }
}
