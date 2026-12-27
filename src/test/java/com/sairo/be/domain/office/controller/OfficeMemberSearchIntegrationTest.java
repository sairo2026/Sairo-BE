package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
class OfficeMemberSearchIntegrationTest extends OpsIntegrationTestBase {

  private static final String URL = "/api/offices/current/memberships";

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;

  private TestData.Staff owner;
  private TestData.Staff sky;
  private TestData.Staff sea;
  private TestData.Staff english;
  private Cookie ownerCookie;
  private Office office;

  @BeforeEach
  void setUp() {
    owner = data().approvedStaff(OfficeMembershipRole.OWNER);
    office = owner.office();
    ownerCookie = cookieOf(owner);
    sky = staffNamed(OfficeMembershipRole.AGENT, "김하늘");
    sea = staffNamed(OfficeMembershipRole.DEPUTY, "박바다");
    english = staffNamed(OfficeMembershipRole.AGENT, "Park Sky");
  }

  private TestData data() {
    return new TestData(appUserRepository, officeRepository, officeMembershipRepository);
  }

  private Cookie cookieOf(TestData.Staff staff) {
    return sessions.cookie(
        sessions.createMemberSession(staff.principal(), Instant.now(), Instant.now()));
  }

  private TestData.Staff staffNamed(OfficeMembershipRole role, String name) {
    AppUser user = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().name(name).build());
    return data().approvedStaffIn(office, user, role);
  }

  private MockHttpServletRequestBuilder list(Cookie cookie, String... params) {
    MockHttpServletRequestBuilder builder = get(URL).cookie(cookie);
    for (int i = 0; i < params.length; i += 2) {
      builder.param(params[i], params[i + 1]);
    }
    return builder;
  }

  @Test
  void q가_없으면_기존과_같은_목록과_건수를_준다() throws Exception {
    mockMvc
        .perform(list(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(4))
        .andExpect(jsonPath("$.items.length()").value(4))
        .andExpect(jsonPath("$.page").value(0))
        .andExpect(jsonPath("$.size").value(25));
    mockMvc
        .perform(list(ownerCookie, "q", "   "))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(4));
  }

  @Test
  void q는_이름의_일부를_대소문자_구분_없이_찾고_대표에게는_상세를_준다() throws Exception {
    mockMvc
        .perform(list(ownerCookie, "q", "하늘"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].membershipId").value(sky.membership().getId()))
        .andExpect(jsonPath("$.items[0].displayName").value("김하늘"))
        .andExpect(jsonPath("$.items[0].userId").value(sky.user().getId()))
        .andExpect(jsonPath("$.items[0].billable").value(true));
    mockMvc
        .perform(list(ownerCookie, "q", " PARK sky "))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].membershipId").value(english.membership().getId()));
    mockMvc.perform(list(ownerCookie, "q", "park")).andExpect(jsonPath("$.totalElements").value(1));
    mockMvc.perform(list(ownerCookie, "q", "없는이름")).andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 직원에게는_q로_찾아도_이름과_역할만_준다() throws Exception {
    mockMvc
        .perform(list(cookieOf(sky), "q", "바다"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].membershipId").value(sea.membership().getId()))
        .andExpect(jsonPath("$.items[0].displayName").value("박바다"))
        .andExpect(jsonPath("$.items[0].role").value("DEPUTY"))
        .andExpect(jsonPath("$.items[0].userId").doesNotExist())
        .andExpect(jsonPath("$.items[0].qualificationNumber").doesNotExist())
        .andExpect(jsonPath("$.items[0].billable").doesNotExist());
  }

  @Test
  void q의_와일드카드_문자는_글자로만_비교한다() throws Exception {
    mockMvc.perform(list(ownerCookie, "q", "%")).andExpect(jsonPath("$.totalElements").value(0));
    mockMvc.perform(list(ownerCookie, "q", "_")).andExpect(jsonPath("$.totalElements").value(0));
    mockMvc.perform(list(ownerCookie, "q", "김_늘")).andExpect(jsonPath("$.totalElements").value(0));
    mockMvc.perform(list(ownerCookie, "q", "\\")).andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void q는_전화번호와_이메일_같은_목록에_보이지_않는_값으로는_찾지_않는다() throws Exception {
    AppUser contact =
        appUserRepository.saveAndFlush(
            AppUserBuilder.anAppUser()
                .name("연락처회원")
                .emailLogin("member-search@example.com", "Pw-test-1x")
                .phone("010-1234-5678")
                .build());
    data().approvedStaffIn(office, contact, OfficeMembershipRole.AGENT);
    mockMvc.perform(list(ownerCookie, "q", "연락처")).andExpect(jsonPath("$.totalElements").value(1));
    for (String hidden : new String[] {"01012345678", "010-1234-5678", "5678", "member-search"}) {
      mockMvc
          .perform(list(ownerCookie, "q", hidden))
          .andExpect(jsonPath("$.totalElements").value(0));
    }
  }

  @Test
  void 탈퇴한_구성원은_표시되는_번호_이름으로만_찾는다() throws Exception {
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        sea.user().getId());
    jdbcTemplate.update(
        "UPDATE office_membership SET withdrawn_alias_no = 1 WHERE id = ?",
        sea.membership().getId());
    mockMvc.perform(list(ownerCookie, "q", "박바다")).andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(list(ownerCookie, "q", "탈퇴한 구성원 1"))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].membershipId").value(sea.membership().getId()))
        .andExpect(jsonPath("$.items[0].displayName").value("탈퇴한 구성원 1"));
    mockMvc.perform(list(ownerCookie, "q", "탈퇴")).andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 다른_사무소의_같은_이름은_찾지_않는다() throws Exception {
    TestData.Staff otherOwner = data().approvedStaff(OfficeMembershipRole.OWNER);
    AppUser same = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().name("김하늘").build());
    data().approvedStaffIn(otherOwner.office(), same, OfficeMembershipRole.AGENT);
    mockMvc
        .perform(list(ownerCookie, "q", "김하늘"))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(office.getId()))
        .andExpect(jsonPath("$.items[0].membershipId").value(sky.membership().getId()));
    mockMvc
        .perform(list(cookieOf(otherOwner), "q", "김하늘"))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(otherOwner.office().getId()));
  }

  @Test
  void q는_상태_필터와_권한_규칙을_그대로_따른다() throws Exception {
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED', suspended_at = now(),"
            + " suspension_reason = '점검' WHERE id = ?",
        sea.membership().getId());
    mockMvc
        .perform(list(ownerCookie, "status", "SUSPENDED", "q", "바다"))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].membershipId").value(sea.membership().getId()));
    mockMvc.perform(list(ownerCookie, "q", "바다")).andExpect(jsonPath("$.totalElements").value(0));
    assertError(
        mockMvc.perform(list(cookieOf(sky), "status", "SUSPENDED", "q", "바다")),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(list(cookieOf(sky), "status", "PENDING", "q", "바다")), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(get(URL).param("q", "바다")), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void q의_길이_경계와_쪽_나누기를_검증한다() throws Exception {
    mockMvc
        .perform(list(ownerCookie, "q", "가".repeat(100)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    assertFieldError(mockMvc.perform(list(ownerCookie, "q", "가".repeat(101))), "q", "TOO_LONG");
    mockMvc
        .perform(list(ownerCookie, "q", "park", "page", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items.length()").value(0))
        .andExpect(jsonPath("$.page").value(1));
    assertFieldError(
        mockMvc.perform(list(ownerCookie, "q", "park", "size", "10")), "size", "NOT_ALLOWED");
  }

  @Test
  void 정수_상한을_넘는_오프셋의_쪽은_빈_쪽과_전체_건수를_준다() throws Exception {
    for (String page : new String[] {"21474837", "2147483647"}) {
      mockMvc
          .perform(list(ownerCookie, "page", page, "size", "100"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items.length()").value(0))
          .andExpect(jsonPath("$.totalElements").value(4));
      mockMvc
          .perform(list(ownerCookie, "q", "park", "page", page, "size", "100"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items.length()").value(0))
          .andExpect(jsonPath("$.totalElements").value(1));
    }
  }
}
