package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.OfficeBuilder;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class OfficeSearchIntegrationTest extends AuthIntegrationTestBase {

  private static final String GANGNAM = "서울특별시 강남구";
  private static final String SEOCHO = "서울특별시 서초구";

  @Autowired private OfficeRepository officeRepository;

  private int sequence;
  private Cookie cookie;

  @BeforeEach
  void setUp() {
    cookie = cookieOf(newUser());
  }

  private AppUser newUser() {
    sequence++;
    return saveEmailUser(
        "search" + sequence + "@example.com", String.format("010-6100-%04d", sequence));
  }

  private Cookie cookieOf(AppUser user) {
    return sessions.cookie(
        sessions.createMemberSession(
            new StaffPrincipal(user.getId(), null, null, user.getName(), null),
            Instant.now(),
            Instant.now()));
  }

  private Office verified(String name, String authority, String address) {
    Office office =
        officeRepository.saveAndFlush(
            OfficeBuilder.anOffice()
                .name(name)
                .registrationAuthority(authority)
                .address(address)
                .build());
    approve(office);
    return office;
  }

  private Office verified(String name) {
    return verified(name, GANGNAM, GANGNAM + " 테헤란로 1");
  }

  private void approve(Office office) {
    AppUser applicant = newUser();
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address, applicant_registration_relation,"
            + " resulting_office_id, reviewed_at) SELECT ?, 'APPROVED', entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " name, representative_name, representative_phone, address, '대표', id, now()"
            + " FROM office WHERE id = ?",
        applicant.getId(),
        office.getId());
  }

  private ResultActions search(String name, String region) throws Exception {
    var request = get("/api/offices/search").cookie(cookie);
    if (name != null) {
      request.param("name", name);
    }
    if (region != null) {
      request.param("region", region);
    }
    return mockMvc.perform(request);
  }

  private ResultActions searchByParam(String param, String value) throws Exception {
    return mockMvc.perform(get("/api/offices/search").param(param, value).cookie(cookie));
  }

  private ResultActions suggest(String q, String region) throws Exception {
    var request = get("/api/offices/suggest").cookie(cookie);
    if (q != null) {
      request.param("q", q);
    }
    if (region != null) {
      request.param("region", region);
    }
    return mockMvc.perform(request);
  }

  @Test
  void 이름_일부로_찾고_공개해도_되는_항목만_돌려준다() throws Exception {
    Office office = verified("강남믿음공인중개사사무소");

    String body =
        search("믿음", null)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.items[0].officeId").value(office.getId()))
            .andExpect(jsonPath("$.items[0].name").value("강남믿음공인중개사사무소"))
            .andExpect(jsonPath("$.items[0].entityType").value("INDIVIDUAL"))
            .andExpect(jsonPath("$.items[0].regionLabel").value(GANGNAM))
            .andExpect(jsonPath("$.items[0].registrationAuthority").value(GANGNAM))
            .andExpect(
                jsonPath("$.items[0].licenseNumberMasked").value("*****-****-*" + tail(office)))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(body)
        .doesNotContain(office.getBusinessRegistrationNumber())
        .doesNotContain(office.getRealEstateLicenseNumber())
        .doesNotContain(office.getRepresentativeName())
        .doesNotContain(office.getRepresentativePhone())
        .doesNotContain("테헤란로")
        .doesNotContain("\"address\"")
        .doesNotContain("realEstateLicenseNumber")
        .doesNotContain("businessRegistrationNumber");
  }

  private static String tail(Office office) {
    String license = office.getRealEstateLicenseNumber();
    return license.substring(license.length() - 4);
  }

  @Test
  void 지역은_등록관청과_주소_어디에_맞아도_걸러낸다() throws Exception {
    verified("믿음공인중개사사무소", GANGNAM, GANGNAM + " 테헤란로 1");
    verified("믿음부동산", "경기도 성남시", "경기도 성남시 분당구 정자동 1");

    search("믿음", "강남").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "분당").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "성남").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "서초").andExpect(jsonPath("$.totalElements").value(0));
    search("믿음", null).andExpect(jsonPath("$.totalElements").value(2));
  }

  @Test
  void 같은_상호는_지역과_가린_번호로_구분한다() throws Exception {
    Office gangnam = verified("한빛공인중개사사무소", GANGNAM, GANGNAM + " 테헤란로 1");
    Office seocho = verified("한빛공인중개사사무소", SEOCHO, SEOCHO + " 서초대로 2");

    search("한빛", null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(
            jsonPath("$.items[*].officeId")
                .value(containsInAnyOrder(gangnam.getId().intValue(), seocho.getId().intValue())))
        .andExpect(jsonPath("$.items[*].regionLabel").value(containsInAnyOrder(GANGNAM, SEOCHO)))
        .andExpect(
            jsonPath("$.items[*].licenseNumberMasked")
                .value(
                    containsInAnyOrder(
                        "*****-****-*" + tail(gangnam), "*****-****-*" + tail(seocho))));
    search("한빛", "서초")
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(seocho.getId()));
  }

  @Test
  void 지역_없이도_이름이_두_글자_이상이면_검색한다() throws Exception {
    verified("믿음공인중개사사무소");

    search("믿음", null).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
    search("  믿음\t ", null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 이름이_한_글자이거나_조건이_없으면_400이다() throws Exception {
    verified("믿음공인중개사사무소");

    assertFieldError(search("믿", null), "name", "TOO_SHORT");
    assertFieldError(search("  믿  ", GANGNAM), "name", "TOO_SHORT");
    assertFieldError(search(null, null), "name", "REQUIRED");
    assertFieldError(search("   ", null), "name", "REQUIRED");
    assertFieldError(search(null, "강남"), "name", "REQUIRED");
    assertFieldError(search("가".repeat(51), null), "name", "TOO_LONG");
    assertFieldError(search("믿음", "가".repeat(51)), "region", "TOO_LONG");
  }

  @Test
  void 이름의_와일드카드_문자는_글자로만_비교한다() throws Exception {
    verified("믿음공인중개사사무소");

    search("믿%", null).andExpect(jsonPath("$.totalElements").value(0));
    search("믿_", null).andExpect(jsonPath("$.totalElements").value(0));
    search("%%", null).andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 인증_완료되고_폐업하지_않은_사무소만_나온다() throws Exception {
    Office active = verified("믿음공인중개사사무소");
    Office closed = verified("믿음폐업공인중개사사무소");
    jdbcTemplate.update("UPDATE office SET closed_at = now() WHERE id = ?", closed.getId());
    officeRepository.saveAndFlush(
        OfficeBuilder.anOffice()
            .name("믿음미인증공인중개사사무소")
            .registrationAuthority(GANGNAM)
            .address(GANGNAM + " 테헤란로 9")
            .build());

    search("믿음", null)
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(active.getId()));
    suggest("믿음", null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].officeId").value(active.getId()));
  }

  @Test
  void 개설등록번호_정확_검색은_일치하는_한_건만_주고_없으면_빈_목록이다() throws Exception {
    Office office = verified("믿음공인중개사사무소");
    verified("다른공인중개사사무소");

    String body =
        searchByParam("licenseNumber", office.getRealEstateLicenseNumber())
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].officeId").value(office.getId()))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(body)
        .doesNotContain(office.getRealEstateLicenseNumber())
        .doesNotContain(office.getBusinessRegistrationNumber())
        .doesNotContain(office.getRepresentativePhone())
        .doesNotContain(office.getRepresentativeName());
    searchByParam("licenseNumber", "11110-2026")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0))
        .andExpect(jsonPath("$.items.length()").value(0));
    searchByParam("licenseNumber", "99999-9999-99999")
        .andExpect(jsonPath("$.totalElements").value(0))
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void 사업자등록번호_정확_검색도_한_건만_주고_번호와_연락처는_숨긴다() throws Exception {
    Office office = verified("믿음공인중개사사무소");
    String hyphenated =
        office.getBusinessRegistrationNumber().replaceFirst("(\\d{3})(\\d{2})(\\d{5})", "$1-$2-$3");

    for (String number : new String[] {office.getBusinessRegistrationNumber(), hyphenated}) {
      String body =
          searchByParam("businessRegistrationNumber", number)
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.totalElements").value(1))
              .andExpect(jsonPath("$.items[0].officeId").value(office.getId()))
              .andReturn()
              .getResponse()
              .getContentAsString();
      assertThat(body)
          .doesNotContain(office.getBusinessRegistrationNumber())
          .doesNotContain(office.getRepresentativePhone());
    }
    searchByParam("businessRegistrationNumber", "9999999999")
        .andExpect(jsonPath("$.totalElements").value(0))
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void 검색_결과는_이름_앞부분_일치를_먼저_이름순으로_준다() throws Exception {
    verified("가나믿음부동산");
    verified("믿음부동산");
    verified("다라믿음부동산");

    search("믿음", null)
        .andExpect(jsonPath("$.items[*].name").value(contains("믿음부동산", "가나믿음부동산", "다라믿음부동산")));
  }

  @Test
  void 페이지_크기는_최대_10건이다() throws Exception {
    for (int i = 0; i < 12; i++) {
      verified(String.format("믿음공인중개사사무소%02d", i));
    }

    search("믿음", null)
        .andExpect(jsonPath("$.size").value(10))
        .andExpect(jsonPath("$.totalElements").value(12))
        .andExpect(jsonPath("$.items.length()").value(10));
    mockMvc
        .perform(get("/api/offices/search").param("name", "믿음").param("size", "100").cookie(cookie))
        .andExpect(jsonPath("$.size").value(10))
        .andExpect(jsonPath("$.items.length()").value(10));
    mockMvc
        .perform(get("/api/offices/search").param("name", "믿음").param("page", "1").cookie(cookie))
        .andExpect(jsonPath("$.page").value(1))
        .andExpect(jsonPath("$.totalElements").value(12))
        .andExpect(jsonPath("$.items.length()").value(2));
    mockMvc
        .perform(get("/api/offices/search").param("name", "믿음").param("page", "5").cookie(cookie))
        .andExpect(jsonPath("$.totalElements").value(12))
        .andExpect(jsonPath("$.items.length()").value(0));
    assertError(
        mockMvc.perform(
            get("/api/offices/search").param("name", "믿음").param("size", "3").cookie(cookie)),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 자동완성은_최대_열_건이고_이름_앞부분_일치가_먼저다() throws Exception {
    for (int i = 0; i < 3; i++) {
      verified("다른세종공인중개사사무소" + i);
    }
    for (int i = 0; i < 12; i++) {
      verified(String.format("세종공인중개사사무소%02d", i));
    }

    suggest("세종", null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(10))
        .andExpect(jsonPath("$[*].name").value(everyItem(startsWith("세종"))))
        .andExpect(jsonPath("$[0].regionLabel").value(GANGNAM))
        .andExpect(jsonPath("$[0].licenseNumberMasked").exists())
        .andExpect(jsonPath("$[0].registrationAuthority").value(GANGNAM))
        .andExpect(jsonPath("$[0].entityType").value("INDIVIDUAL"))
        .andExpect(jsonPath("$[0].realEstateLicenseNumber").doesNotExist())
        .andExpect(jsonPath("$[0].address").doesNotExist());
  }

  @Test
  void 자동완성은_앞부분_일치를_먼저_주고_지역으로_좁힌다() throws Exception {
    verified("가나믿음부동산", SEOCHO, SEOCHO + " 서초대로 1");
    verified("믿음부동산", GANGNAM, GANGNAM + " 테헤란로 1");
    verified("다라믿음부동산", GANGNAM, GANGNAM + " 테헤란로 2");

    suggest("믿음", null)
        .andExpect(jsonPath("$[*].name").value(contains("믿음부동산", "가나믿음부동산", "다라믿음부동산")));
    suggest("믿음", "강남").andExpect(jsonPath("$[*].name").value(contains("믿음부동산", "다라믿음부동산")));
    suggest("믿음", "분당").andExpect(jsonPath("$.length()").value(0));
  }

  @Test
  void 자동완성은_두_글자_미만과_숫자_번호_모양_검색어를_거절한다() throws Exception {
    verified("믿음공인중개사사무소");

    assertFieldError(suggest("믿", null), "q", "TOO_SHORT");
    assertFieldError(suggest(null, null), "q", "REQUIRED");
    assertFieldError(suggest("가".repeat(51), null), "q", "TOO_LONG");
    assertFieldError(suggest("1234", null), "q", "INVALID_FORMAT");
    assertFieldError(suggest("123-45-67890", null), "q", "INVALID_FORMAT");
    assertFieldError(suggest("11110-2026", null), "q", "INVALID_FORMAT");
    suggest("1등부동산", null).andExpect(status().isOk());
  }

  @Test
  void 로그인이_없으면_검색과_자동완성과_조회는_401이다() throws Exception {
    assertError(
        mockMvc.perform(get("/api/offices/search").param("name", "믿음")), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(get("/api/offices/suggest").param("q", "믿음")), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(
            get("/api/offices/lookup")
                .param("entityType", "INDIVIDUAL")
                .param("registrationAuthority", GANGNAM)
                .param("realEstateLicenseNumber", "1")),
        ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 검색은_사용자당_분당_30회까지이고_31번째는_429다() throws Exception {
    verified("믿음공인중개사사무소");
    for (int i = 0; i < 30; i++) {
      search("믿음", null).andExpect(status().isOk());
    }

    assertError(search("믿음", null), ErrorCode.RATE_LIMITED)
        .andExpect(jsonPath("$.retryAfterSeconds").isNumber());
    mockMvc
        .perform(get("/api/offices/search").param("name", "믿음").cookie(cookieOf(newUser())))
        .andExpect(status().isOk());
    suggest("믿음", null).andExpect(status().isOk());
  }

  @Test
  void 입력이_잘못된_검색은_호출_횟수에_세지_않는다() throws Exception {
    for (int i = 0; i < 31; i++) {
      assertFieldError(search("믿", null), "name", "TOO_SHORT");
    }

    search("믿음", null).andExpect(status().isOk());
  }

  @Test
  void 번호_정확_검색은_사용자당_10분에_10회까지이고_11번째는_429다() throws Exception {
    Office office = verified("믿음공인중개사사무소");
    for (int i = 0; i < 10; i++) {
      searchByParam("licenseNumber", office.getRealEstateLicenseNumber())
          .andExpect(status().isOk());
    }

    assertError(
            searchByParam("businessRegistrationNumber", office.getBusinessRegistrationNumber()),
            ErrorCode.RATE_LIMITED)
        .andExpect(jsonPath("$.retryAfterSeconds").isNumber());
    assertError(
        searchByParam("licenseNumber", office.getRealEstateLicenseNumber()),
        ErrorCode.RATE_LIMITED);
    search("믿음", null).andExpect(status().isOk());
  }

  @Test
  void 자동완성은_사용자당_분당_60회까지이고_61번째는_429다() throws Exception {
    verified("믿음공인중개사사무소");
    for (int i = 0; i < 60; i++) {
      suggest("믿음", null).andExpect(status().isOk());
    }

    assertError(suggest("믿음", null), ErrorCode.RATE_LIMITED)
        .andExpect(jsonPath("$.retryAfterSeconds").isNumber());
    search("믿음", null).andExpect(status().isOk());
  }

  @Test
  void 사무소_존재_조회는_사용자당_10분에_10회까지이고_11번째는_429다() throws Exception {
    for (int i = 0; i < 10; i++) {
      lookup().andExpect(status().isOk());
    }

    assertError(lookup(), ErrorCode.RATE_LIMITED)
        .andExpect(jsonPath("$.retryAfterSeconds").isNumber());
  }

  private ResultActions lookup() throws Exception {
    return mockMvc.perform(
        get("/api/offices/lookup")
            .param("entityType", "INDIVIDUAL")
            .param("registrationAuthority", GANGNAM)
            .param("realEstateLicenseNumber", "없는번호")
            .cookie(cookie));
  }
}
