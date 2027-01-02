package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.contract.service.ContractFollowupService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.contract.followup-extended-enabled=true",
      "sairo.contract.followup-extended-from=2020-01-01"
    })
class ContractImportScheduleIntegrationTest extends ContractImportIntegrationTest {

  @Autowired private ContractFollowupService followupService;

  @Override
  List<String> upcomingTasks() {
    return List.of("CONTRACT_BALANCE TODO 20", "CONTRACT_MOVE_IN TODO 20");
  }

  @Test
  void 배치도_가져올_때_이미_지난_잔금과_입주는_업무로_만들지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    importBase(cookie);
    executeBatch(cookie, upload(cookie, current("K-1"), upcoming("K-2")));

    followupService.createExtendedDue();
    assertThat(contractTasks()).isEqualTo(upcomingTasks());

    jdbcTemplate.update("DELETE FROM task");
    followupService.createExtendedDue();
    assertThat(contractTasks()).isEqualTo(upcomingTasks());
  }
}
