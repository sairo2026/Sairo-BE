package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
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
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.OfficeBuilder;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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

  private Office verifiedWith(
      String name, String authority, String address, String license, String businessNumber) {
    Office office =
        officeRepository.saveAndFlush(
            OfficeBuilder.anOffice()
                .name(name)
                .registrationAuthority(authority)
                .address(address)
                .licenseNumber(license)
                .businessNumber(businessNumber)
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

  private ResultActions searchByParamWithRegion(String param, String value, String region)
      throws Exception {
    return mockMvc.perform(
        get("/api/offices/search").param(param, value).param("region", region).cookie(cookie));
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
    search("믿음", "정자동").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "성남").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "서초").andExpect(jsonPath("$.totalElements").value(0));
    search("믿음", null).andExpect(jsonPath("$.totalElements").value(2));
  }

  @Test
  void 지역은_도로명과_건물번호와_상세_주소에는_맞추지_않는다() throws Exception {
    Office entrance = verified("믿음출입구부동산", GANGNAM, GANGNAM + " 지하출입구 1");
    verified("믿음성남부동산", "경기도 성남시", "경기도 성남시 지하출입구");
    verified("믿음분당부동산", "경기도 성남시", "경기도 성남시 분당구 정자동 1");
    search("믿음", "지하출입구").andExpect(jsonPath("$.totalElements").value(0));
    suggest("믿음", "지하출입구").andExpect(jsonPath("$.length()").value(0));
    search("믿음출입구", null).andExpect(jsonPath("$.items[0].regionLabel").value(GANGNAM));
    search("믿음성남", null).andExpect(jsonPath("$.items[0].regionLabel").value("경기도 성남시"));
    search("믿음분당", null).andExpect(jsonPath("$.items[0].regionLabel").value("경기도 성남시 분당구"));
    search("믿음", "분당구").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "출입구").andExpect(jsonPath("$.totalElements").value(0));

    Office detailed = verified("믿음공인중개사사무소", GANGNAM, GANGNAM + " 테헤란로 123 삼성빌딩 4층 402호");

    for (String detail : new String[] {"테헤란로", "123", "삼성빌딩", "4층", "402호"}) {
      search("믿음", detail).andExpect(jsonPath("$.totalElements").value(0));
      suggest("믿음", detail).andExpect(jsonPath("$.length()").value(0));
    }
    String body =
        search("믿음", "강남")
            .andExpect(jsonPath("$.totalElements").value(2))
            .andExpect(
                jsonPath("$.items[*].officeId")
                    .value(
                        containsInAnyOrder(
                            entrance.getId().intValue(), detailed.getId().intValue())))
            .andExpect(jsonPath("$.items[*].regionLabel").value(everyItem(is(GANGNAM))))
            .andReturn()
            .getResponse()
            .getContentAsString();
    suggest("믿음", "강남")
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[*].regionLabel").value(everyItem(is(GANGNAM))));
    assertThat(body)
        .doesNotContain("테헤란로")
        .doesNotContain("삼성빌딩")
        .doesNotContain("402호")
        .doesNotContain("지하출입구");
  }

  @Test
  void 같은_사업자번호의_지점은_목록으로_모두_나오고_지역은_번호_검색에_영향을_주지_않는다() throws Exception {
    Office gangnam =
        verifiedWith("믿음공인중개사사무소", GANGNAM, GANGNAM + " 테헤란로 1", "11680-2020-00111", "1234567890");
    Office seocho =
        verifiedWith(
            "믿음공인중개사사무소 서초점", SEOCHO, SEOCHO + " 서초대로 2", "11650-2020-00222", "1234567890");

    searchByParam("businessRegistrationNumber", "123-45-67890")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(
            jsonPath("$.items[*].officeId")
                .value(containsInAnyOrder(gangnam.getId().intValue(), seocho.getId().intValue())))
        .andExpect(jsonPath("$.items[*].regionLabel").value(containsInAnyOrder(GANGNAM, SEOCHO)))
        .andExpect(
            jsonPath("$.items[*].licenseNumberMasked")
                .value(containsInAnyOrder("*****-****-*0111", "*****-****-*0222")));
    for (String region : new String[] {"서초", "성남", "가".repeat(80)}) {
      searchByParamWithRegion("businessRegistrationNumber", "1234567890", region)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.totalElements").value(2))
          .andExpect(
              jsonPath("$.items[*].officeId")
                  .value(
                      containsInAnyOrder(gangnam.getId().intValue(), seocho.getId().intValue())));
    }
  }

  @Test
  void 다른_등록관청의_같은_개설등록번호는_목록으로_모두_나오고_지역은_영향을_주지_않는다() throws Exception {
    Office gangnam =
        verifiedWith("믿음공인중개사사무소", GANGNAM, GANGNAM + " 테헤란로 1", "2020-00123", "2222222222");
    Office seocho =
        verifiedWith("한빛공인중개사사무소", SEOCHO, SEOCHO + " 서초대로 2", "2020-00123", "3333333333");

    searchByParam("licenseNumber", "2020-00123")
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(
            jsonPath("$.items[*].officeId")
                .value(containsInAnyOrder(gangnam.getId().intValue(), seocho.getId().intValue())))
        .andExpect(jsonPath("$.items[*].regionLabel").value(containsInAnyOrder(GANGNAM, SEOCHO)));
    searchByParamWithRegion("licenseNumber", "2020-00123", "서초구")
        .andExpect(jsonPath("$.totalElements").value(2));
  }

  @Test
  void 번호_정확_검색은_요청한_크기와_오프셋대로_id_순으로_나눈다() throws Exception {
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      ids.add(
          verifiedWith(
                  String.format("믿음지점%02d", 11 - i),
                  GANGNAM,
                  GANGNAM + " 테헤란로 " + i,
                  String.format("11680-2020-%05d", 500 + i),
                  "4444444444")
              .getId());
    }

    searchByParam("businessRegistrationNumber", "4444444444")
        .andExpect(jsonPath("$.size").value(25))
        .andExpect(jsonPath("$.totalElements").value(12))
        .andExpect(jsonPath("$.items.length()").value(12))
        .andExpect(jsonPath("$.items[0].officeId").value(ids.get(0)))
        .andExpect(jsonPath("$.items[11].officeId").value(ids.get(11)));
    numberPage("4444444444", 0, 10)
        .andExpect(jsonPath("$.size").value(10))
        .andExpect(jsonPath("$.items.length()").value(10));
    numberPage("4444444444", 1, 10)
        .andExpect(jsonPath("$.page").value(1))
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].officeId").value(ids.get(10)))
        .andExpect(jsonPath("$.items[1].officeId").value(ids.get(11)));
    numberPage("4444444444", 0, 50)
        .andExpect(jsonPath("$.size").value(50))
        .andExpect(jsonPath("$.items.length()").value(12));
    numberPage("4444444444", 0, 100).andExpect(jsonPath("$.size").value(100));
    numberPage("4444444444", 1, 25).andExpect(jsonPath("$.items.length()").value(0));
    assertError(numberPage("4444444444", 0, 3), ErrorCode.INVALID_REQUEST);
  }

  private ResultActions numberPage(String businessNumber, int page, int size) throws Exception {
    return mockMvc.perform(
        get("/api/offices/search")
            .param("businessRegistrationNumber", businessNumber)
            .param("page", String.valueOf(page))
            .param("size", String.valueOf(size))
            .cookie(cookie));
  }

  @Test
  void 사업자등록번호는_숫자_열_자리가_아니면_조회_전에_400이다() throws Exception {
    for (String bad :
        new String[] {"12345", "abcdefghij", "123-45-6789", "12345678901", "1234 5678 90"}) {
      assertFieldError(
          searchByParam("businessRegistrationNumber", bad),
          "businessRegistrationNumber",
          "INVALID_FORMAT");
    }
    for (int i = 0; i < 12; i++) {
      assertFieldError(
          searchByParam("businessRegistrationNumber", "12345"),
          "businessRegistrationNumber",
          "INVALID_FORMAT");
    }
    searchByParam("businessRegistrationNumber", "1234567890").andExpect(status().isOk());
  }

  @Test
  void 사업자등록번호는_하이픈을_뺀_뒤에만_길이를_보고_비ASCII_공백은_공백으로_보지_않는다() throws Exception {
    Office office =
        verifiedWith("믿음공인중개사사무소", GANGNAM, GANGNAM + " 테헤란로 1", "11680-2020-00777", "1234567890");

    searchByParam("businessRegistrationNumber", "-".repeat(60) + "1234567890" + "-".repeat(10))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(office.getId()));
    searchByParam("businessRegistrationNumber", "  123-45-67890  ")
        .andExpect(jsonPath("$.totalElements").value(1));
    assertFieldError(
        searchByParam("businessRegistrationNumber", "\u00a01234567890"),
        "businessRegistrationNumber",
        "INVALID_FORMAT");
    search("믿음", null).andExpect(jsonPath("$.totalElements").value(1));
    mockMvc
        .perform(
            get("/api/offices/search")
                .param("businessRegistrationNumber", "   ")
                .param("name", "믿음")
                .cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 개설등록번호는_길이와_HTML을_검증하고_잘못된_입력은_호출_한도에_세지_않는다() throws Exception {
    assertFieldError(searchByParam("licenseNumber", "1".repeat(31)), "licenseNumber", "TOO_LONG");
    assertFieldError(searchByParam("licenseNumber", "1".repeat(51)), "licenseNumber", "TOO_LONG");
    assertFieldError(
        searchByParam("licenseNumber", "<b>1</b>"), "licenseNumber", "HTML_NOT_ALLOWED");
    for (int i = 0; i < 12; i++) {
      assertFieldError(
          searchByParam("licenseNumber", "<b>1</b>"), "licenseNumber", "HTML_NOT_ALLOWED");
    }
    searchByParam("licenseNumber", "2020-1").andExpect(status().isOk());
  }

  @Test
  void 저장된_긴_상호와_연속_공백_상호도_기존처럼_앞뒤_공백만_자르고_찾는다() throws Exception {
    String longName = "가".repeat(100);
    Office longOffice = verified(longName);
    Office spaced = verified("믿음  공인중개사   사무소");

    search("가".repeat(60), null)
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(longOffice.getId()));
    search(longName, GANGNAM).andExpect(jsonPath("$.totalElements").value(1));
    assertFieldError(search("가".repeat(101), null), "name", "TOO_LONG");
    search("  믿음  공인  ", null)
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(spaced.getId()));
    search("믿음 공인", null).andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 개설등록번호는_저장된_내부_공백을_그대로_두고_앞뒤만_잘라_비교한다() throws Exception {
    Office office =
        verifiedWith("믿음공인중개사사무소", GANGNAM, GANGNAM + " 테헤란로 1", "11680 2020-00123", "5555555555");

    searchByParam("licenseNumber", "11680 2020-00123")
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(office.getId()));
    searchByParam("licenseNumber", "  11680 2020-00123 ")
        .andExpect(jsonPath("$.totalElements").value(1));
    searchByParam("licenseNumber", "11680  2020-00123")
        .andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 응답의_entityType은_기존_필드라_그대로_유지한다() throws Exception {
    verified("믿음공인중개사사무소");

    search("믿음", null).andExpect(jsonPath("$.items[0].entityType").value("INDIVIDUAL"));
    suggest("믿음", null).andExpect(jsonPath("$[0].entityType").value("INDIVIDUAL"));
  }

  @Test
  void 다섯_글자_정상_구도_지역으로_뽑고_출입구_계열은_뺀다() throws Exception {
    verified("믿음마산합포부동산", "경상남도 창원시", "경상남도 창원시 마산합포구 해안대로 1");
    verified("믿음마산회원부동산", "경상남도 창원시", "경상남도 창원시 마산회원구 3.15대로 2");
    verified("믿음출구부동산", GANGNAM, GANGNAM + " 지하출입구 1");

    search("믿음마산합포", null).andExpect(jsonPath("$.items[0].regionLabel").value("경상남도 창원시 마산합포구"));
    search("믿음마산회원", null).andExpect(jsonPath("$.items[0].regionLabel").value("경상남도 창원시 마산회원구"));
    search("믿음", "마산합포구").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "마산회원").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "해안대로").andExpect(jsonPath("$.totalElements").value(0));
    search("믿음출구", null).andExpect(jsonPath("$.items[0].regionLabel").value(GANGNAM));
    search("믿음", "출입구").andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 지역은_앞뒤_공백만_자르고_등록관청은_원문으로_주소는_공백을_접어_비교한다() throws Exception {
    Office authorityOnly = verified("믿음공인중개사사무소", "서울특별시  강남구", "경기도 성남시 분당구 정자동 1");
    Office addressOnly = verified("믿음부동산", "서울특별시 서초구", "서울특별시  서초구 서초대로 1");

    search("믿음", "서울특별시  강남구")
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(authorityOnly.getId()));
    search("믿음", "  서울특별시  강남구 ").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "서울특별시 강남구").andExpect(jsonPath("$.totalElements").value(0));
    search("믿음", "서울특별시  서초구")
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(addressOnly.getId()));
    search("믿음", "서울특별시 서초구").andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 이름과_지역_검색은_대소문자를_가리지_않는다() throws Exception {
    verified("ABC Realty", "Seoul Gangnam", "서울특별시 강남구 테헤란로 1");

    search("abc realty", "SEOUL").andExpect(jsonPath("$.totalElements").value(1));
    search("ABC", null).andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 시도가_생략된_주소도_시군구로_지역을_표시하고_지역으로_찾는다() throws Exception {
    Office office = verified("믿음공인중개사사무소", "경기도 성남시", "성남시 분당구 정자동 1");

    search("믿음", "분당구")
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(office.getId()))
        .andExpect(jsonPath("$.items[0].regionLabel").value("성남시 분당구"));
    suggest("믿음", "분당구").andExpect(jsonPath("$.length()").value(1));
    search("믿음", "정자동").andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 지역은_시군구_바로_뒤의_읍면동까지_찾고_표시에는_넣지_않으며_도로명은_찾지_않는다() throws Exception {
    Office office = verified("믿음공인중개사사무소", "경기도 성남시", "경기도 성남시 분당구 정자동 12 테헤란로 5");

    String body =
        search("믿음", "정자동")
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.items[0].officeId").value(office.getId()))
            .andExpect(jsonPath("$.items[0].regionLabel").value("경기도 성남시 분당구"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(body).doesNotContain("정자동");
    suggest("믿음", "정자").andExpect(jsonPath("$.length()").value(1));
    search("믿음", "분당구 정자동").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "테헤란로").andExpect(jsonPath("$.totalElements").value(0));
    search("믿음", "12").andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 지역은_주소_앞에서_도로명_번호_괄호_앞까지의_읍면동_표기를_모두_찾는다() throws Exception {
    Office sejong = verified("믿음세종부동산", "세종특별자치시", "세종특별자치시 조치원읍 신흥로 1");
    Office seongsu = verified("믿음성수부동산", "서울특별시 성동구", "서울특별시 성동구 성수동1가 656");
    Office yeoksam = verified("믿음역삼부동산", GANGNAM, GANGNAM + " 테헤란로 1 (역삼동)");

    search("믿음", "조치원읍")
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(sejong.getId()))
        .andExpect(jsonPath("$.items[0].regionLabel").value("세종특별자치시"));
    search("믿음", "성수동1가")
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(seongsu.getId()))
        .andExpect(jsonPath("$.items[0].regionLabel").value("서울특별시 성동구"));
    search("믿음", "성동구 성수동").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "역삼동")
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(yeoksam.getId()))
        .andExpect(jsonPath("$.items[0].regionLabel").value(GANGNAM));
    search("믿음", "강남구 역삼동").andExpect(jsonPath("$.totalElements").value(1));
    search("믿음", "신흥로").andExpect(jsonPath("$.totalElements").value(0));
    search("믿음", "656").andExpect(jsonPath("$.totalElements").value(0));
    search("믿음", "테헤란로").andExpect(jsonPath("$.totalElements").value(0));
    suggest("믿음", "조치원").andExpect(jsonPath("$.length()").value(1));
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
    assertFieldError(search("  믿  ", null), "name", "TOO_SHORT");
    assertFieldError(search(null, null), "name", "REQUIRED");
    assertFieldError(search("   ", null), "name", "REQUIRED");
    assertFieldError(search(null, "강남"), "name", "REQUIRED");
    assertFieldError(search("가".repeat(101), null), "name", "TOO_LONG");
    assertFieldError(search("믿음", "가".repeat(101)), "region", "TOO_LONG");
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
  void 개설등록번호_정확_검색은_일치하는_사무소만_주고_없으면_빈_목록이다() throws Exception {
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
  void 사업자등록번호_정확_검색도_일치하는_사무소만_주고_번호와_연락처는_숨긴다() throws Exception {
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
  void 검색_결과는_기존처럼_사무소_번호_순서로_준다() throws Exception {
    verified("가나믿음부동산");
    verified("믿음부동산");
    verified("다라믿음부동산");

    search("믿음", null)
        .andExpect(jsonPath("$.items[*].name").value(contains("가나믿음부동산", "믿음부동산", "다라믿음부동산")));
  }

  @Test
  void 이름_검색의_크기는_기존처럼_10_25_50_100을_그대로_쓰고_기본은_25다() throws Exception {
    for (int i = 0; i < 12; i++) {
      verified(String.format("믿음공인중개사사무소%02d", i));
    }

    search("믿음", null)
        .andExpect(jsonPath("$.size").value(25))
        .andExpect(jsonPath("$.totalElements").value(12))
        .andExpect(jsonPath("$.items.length()").value(12));
    namePage("믿음", 0, 10)
        .andExpect(jsonPath("$.size").value(10))
        .andExpect(jsonPath("$.items.length()").value(10));
    namePage("믿음", 1, 10)
        .andExpect(jsonPath("$.page").value(1))
        .andExpect(jsonPath("$.totalElements").value(12))
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].name").value("믿음공인중개사사무소10"));
    namePage("믿음", 0, 100)
        .andExpect(jsonPath("$.size").value(100))
        .andExpect(jsonPath("$.items.length()").value(12));
    namePage("믿음", 5, 10)
        .andExpect(jsonPath("$.totalElements").value(12))
        .andExpect(jsonPath("$.items.length()").value(0));
    assertError(namePage("믿음", 0, 3), ErrorCode.INVALID_REQUEST);
  }

  private ResultActions namePage(String name, int page, int size) throws Exception {
    return mockMvc.perform(
        get("/api/offices/search")
            .param("name", name)
            .param("page", String.valueOf(page))
            .param("size", String.valueOf(size))
            .cookie(cookie));
  }

  @Test
  void 이름이_한_글자여도_지역이_함께_있으면_기존처럼_검색한다() throws Exception {
    Office office = verified("한빛공인중개사사무소", "서울특별시 종로구", "서울특별시 종로구 종로 1");
    verified("믿음공인중개사사무소", GANGNAM, GANGNAM + " 테헤란로 1");

    search("한", "종로")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeId").value(office.getId()));
    assertFieldError(search("한", null), "name", "TOO_SHORT");
    assertFieldError(search(null, "종로"), "name", "REQUIRED");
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

  @Test
  void 내부_시험으로_분류한_사무소는_모든_검색과_존재_조회에서_빠지고_해제하면_다시_나온다() throws Exception {
    Office general = verified("믿음일반공인중개사");
    Office test = verified("믿음시험공인중개사");
    long operator = new BillingFixtures(jdbcTemplate).creatorOperator();
    recordClassification(test, "CLASSIFY", operator);

    search("믿음", null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[*].officeId").value(contains(general.getId().intValue())));
    search("믿음", "강남").andExpect(jsonPath("$.totalElements").value(1));
    suggest("믿음", null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[*].officeId").value(contains(general.getId().intValue())));
    searchByParam("licenseNumber", test.getRealEstateLicenseNumber())
        .andExpect(jsonPath("$.totalElements").value(0));
    searchByParam("businessRegistrationNumber", test.getBusinessRegistrationNumber())
        .andExpect(jsonPath("$.totalElements").value(0));
    lookup(test).andExpect(status().isOk()).andExpect(jsonPath("$.existingOfficeId").isEmpty());

    recordClassification(test, "RELEASE", operator);
    search("믿음", null).andExpect(jsonPath("$.totalElements").value(2));
    lookup(test).andExpect(jsonPath("$.existingOfficeId").value(test.getId()));
  }

  private void recordClassification(Office office, String action, long operator) {
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, ?, ?, '시험')",
        office.getId(),
        action,
        operator);
  }

  private ResultActions lookup(Office office) throws Exception {
    return mockMvc.perform(
        get("/api/offices/lookup")
            .param("entityType", "INDIVIDUAL")
            .param("registrationAuthority", office.getRegistrationAuthority())
            .param("realEstateLicenseNumber", office.getRealEstateLicenseNumber())
            .cookie(cookie));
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
