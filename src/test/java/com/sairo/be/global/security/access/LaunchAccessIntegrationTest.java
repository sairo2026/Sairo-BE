package com.sairo.be.global.security.access;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportExecutionService;
import com.sairo.be.domain.migration.service.ImportMappingService;
import com.sairo.be.domain.migration.service.ImportUploadService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
class LaunchAccessIntegrationTest extends VisitIntegrationTestBase {

  @Autowired private ImportUploadService importUploadService;
  @Autowired private ImportMappingService importMappingService;
  @Autowired private ImportExecutionService importExecutionService;

  @DynamicPropertySource
  static void closeUnapprovedFeatures(DynamicPropertyRegistry registry) {
    registry.add("sairo.launch.member-signup", () -> false);
    registry.add("sairo.launch.office-admission", () -> false);
    registry.add("sairo.launch.customer-intake", () -> false);
    registry.add("sairo.launch.customer-email-verification", () -> false);
    registry.add("sairo.google-sheets.enabled", () -> true);
    registry.add("sairo.google-sheets.client-id", () -> "client");
    registry.add("sairo.google-sheets.picker-api-key", () -> "picker");
    registry.add("sairo.google-sheets.app-id", () -> "1234");
  }

  @Test
  void closedIntakeDoesNotOfferGoogleSheets() throws Exception {
    var session = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String url : new String[] {"/api/import-batches", "/api/import-batches?page=0&size=25"}) {
      mockMvc
          .perform(authedGet(url, session))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.googleSheets").doesNotHaveJsonPath());
    }
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/google-sheets", "{}", session)),
        ErrorCode.FEATURE_NOT_OPEN);
  }

  @Test
  void closedIntakeBlocksRelationPreviewAndConfirmation() throws Exception {
    var owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String action : new String[] {"preview", "confirm"}) {
      assertError(
          mockMvc.perform(jsonPostAs("/api/import-relations/" + action, "{}", owner)),
          ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  @Test
  void closedSignupDoesNotSendMailOrSmsAndExistingAccountCanLogInAndRecover() throws Exception {
    String email = "launch-check@example.test";
    String emailBody = "{\"email\":\"" + email + "\"}";
    mockMvc
        .perform(get("/api/public/launch-availability"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().string("Cross-Origin-Resource-Policy", "same-site"))
        .andExpect(jsonPath("$.memberSignup").value(false))
        .andExpect(jsonPath("$.officeAdmission").value(false))
        .andExpect(jsonPath("$.customerIntake").value(false))
        .andExpect(jsonPath("$.customerEmailVerification").value(false))
        .andExpect(jsonPath("$.buildingLookupAvailable").value(false))
        .andExpect(jsonPath("$.workSharingAvailable").value(true))
        .andExpect(jsonPath("$.*", hasSize(6)));
    mockMvc
        .perform(
            jsonPost(
                "/api/auth/signup/email/verification", "{\"email\":\"unregistered@example.test\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.accepted").value(true));
    assertError(
        mockMvc.perform(jsonPost("/api/auth/signup/email", "{}")), ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(
            jsonPost(
                "/api/auth/phone-verification",
                "{\"phone\":\"01023456789\",\"purpose\":\"SIGNUP\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.accepted").value(true));
    assertThat(mailSender.sent()).isEmpty();
    assertThat(smsSender.sent()).isEmpty();

    saveEmailUser(email, null);
    mockMvc
        .perform(jsonPost("/api/auth/signup/email/verification", emailBody))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.accepted").value(true));
    String ticket =
        json(mockMvc
                .perform(
                    jsonPost(
                        "/api/auth/signup/email/verify",
                        "{\"token\":" + quote(flow.lastMailToken(email)) + "}"))
                .andExpect(status().isOk())
                .andReturn())
            .get("verifiedEmailTicket")
            .asText();
    mockMvc
        .perform(get("/api/auth/recovery-options").param("verifiedEmailTicket", ticket))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.existingAccountFound").value(true));
    var session = login(email, PASSWORD);
    mockMvc.perform(get("/api/me").cookie(session)).andExpect(status().isOk());
    assertError(
        mockMvc.perform(jsonPost("/api/office-registrations", "{}", session)),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(jsonPost("/api/auth/password/reset-request", emailBody))
        .andExpect(status().isOk());
    assertThat(mailSender.sent()).hasSize(2);
  }

  @Test
  void kakaoDoesNotCreatePendingAccountWhenClosedAndExistingAccountStillLogsIn() throws Exception {
    String providerKey = "6001931";
    var start = flow.startKakao("/api/auth/kakao/start", null);
    mockMvc
        .perform(
            get("/api/auth/kakao/callback")
                .cookie(start.cookie())
                .param("code", providerKey)
                .param("state", start.state()))
        .andExpect(status().is3xxRedirection())
        .andExpect(
            header()
                .string(
                    "Location", org.hamcrest.Matchers.endsWith("/login?error=FEATURE_NOT_OPEN")));
    assertThat(appUserRepository.findByKakaoProviderKey(providerKey)).isEmpty();

    var existing = AppUserBuilder.anAppUser().kakaoProviderKey(providerKey).build();
    existing.completeKakaoSignup("QA returning member", "010-0000-0193", null, null);
    appUserRepository.saveAndFlush(existing);
    var returning = flow.startKakao("/api/auth/kakao/start", null);
    mockMvc
        .perform(
            get("/api/auth/kakao/callback")
                .cookie(returning.cookie())
                .param("code", providerKey)
                .param("state", returning.state()))
        .andExpect(status().is3xxRedirection())
        .andExpect(header().string("Location", org.hamcrest.Matchers.endsWith("/office/start")));
  }

  @Test
  void existingVisitLinkStillAcceptsTimesWhileExternalEmailAndNewCustomerIntakeAreBlocked()
      throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var session = cookieOf(owner);
    assertError(
        mockMvc.perform(jsonPostAs("/api/customers", "{}", session)), ErrorCode.FEATURE_NOT_OPEN);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "QA Guest");
    assertError(
        mockMvc.perform(jsonPatchAs("/api/customers/" + customer, "{}", session, 1)),
        ErrorCode.FEATURE_NOT_OPEN);
    long property = newProperty(session);
    assertError(
        mockMvc.perform(jsonPostAs("/api/properties/" + property + "/contracts", "{}", session)),
        ErrorCode.FEATURE_NOT_OPEN);
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", "qa@example.test", customer);
    LocalDate start = today().plusDays(10);
    long coordination =
        createCoordination(session, customer, null, start, start.plusDays(10), property)
            .get("coordinationId")
            .longValue();
    String link = "/api/public/customer-visit-links/" + issueToken(session, coordination);
    assertError(mockMvc.perform(jsonPost(link + "/portal/otp", "{}")), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(mailSender.sent()).isEmpty();
    String availableTimes =
        """
        {"acknowledgedNoticeVersion":"%s",%s,"timeSlots":[
          {"startsAt":"%sT10:00:00+09:00","endsAt":"%sT12:00:00+09:00"}
        ]}
        """
            .formatted(NOTICE_VERSION, CONSENT_FIELD, start, start);
    mockMvc
        .perform(jsonPostAs(link + "/available-times", availableTimes, null))
        .andExpect(status().isOk());
  }

  @Test
  void closedIntakeDoesNotStoreCorrectionsToAnExistingFailedImportRow() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var principal = owner.principal();
    var session = cookieOf(owner);
    var csv =
        new MockMultipartFile(
            "file",
            "customers.csv",
            "text/csv",
            "Name,Email\nQA Person,invalid-email\n".getBytes(StandardCharsets.UTF_8));
    var batch = importUploadService.upload(principal, csv, "CUSTOMER", null);
    var mapping =
        """
        {"sourceSystem":"fixture","mappings":[
          {"sourceColumn":"Name","targetField":"customerName"},
          {"sourceColumn":"Email","targetField":"customerEmail"}
        ]}
        """;
    String base = "/api/import-batches/" + batch.batchId();
    assertError(
        mockMvc.perform(jsonPutAs(base + "/mapping", mapping, session, batch.version())),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                base + "/sheet",
                "{\"sheetName\":" + quote(batch.selectedSheetName()) + "}",
                session,
                batch.version())),
        ErrorCode.FEATURE_NOT_OPEN);
    importMappingService.confirm(
        principal, batch.batchId(), batch.version(), new ObjectMapper().readTree(mapping));
    importExecutionService.execute(principal, batch.batchId(), null);

    mockMvc
        .perform(authedGet(base + "/rows?outcome=FAILED", session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rows[0].rowNumber").value(2));
    assertError(
        mockMvc.perform(
            jsonPutAs(
                base + "/rows/2/correction",
                "{\"values\":{\"customerEmail\":\"qa-correction@example.test\"}}",
                session,
                null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT corrected_values IS NULL FROM import_row_result"
                    + " WHERE batch_id = ? AND source_row_number = 2",
                Boolean.class,
                batch.batchId()))
        .isTrue();
  }
}
