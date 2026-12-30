package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@IntegrationTest
class ResponseCacheControlIntegrationTest extends AuthIntegrationTestBase {

  private static final Set<String> PUBLIC_DOCUMENTS =
      Set.of(
          "/api/legal-notices/catalog",
          "/api/policy-documents",
          "/api/public/company-info",
          "/api/public/pricing");

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping mappings;

  @Autowired private OfficeRepository offices;
  @Autowired private OfficeMembershipRepository memberships;

  @Test
  void 공개_문서를_뺀_모든_조회_응답은_브라우저에_저장하지_않게_한다() throws Exception {
    TestData.Staff owner =
        new TestData(appUserRepository, offices, memberships)
            .approvedStaff(OfficeMembershipRole.OWNER);
    Cookie session = kakaoSessionFor(owner.user());
    Set<String> paths = new TreeSet<>();
    mappings
        .getHandlerMethods()
        .forEach(
            (info, method) -> {
              Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
              if (methods.isEmpty() || methods.contains(RequestMethod.GET)) {
                paths.addAll(info.getPatternValues());
              }
            });
    paths.removeIf(path -> !path.startsWith("/api/"));

    List<String> storable = new ArrayList<>();
    for (String path : paths) {
      for (Cookie cookie : new Cookie[] {session, null}) {
        var request = get(path.replaceAll("\\{[^/]+}", "1"));
        MockHttpServletResponse response =
            mockMvc
                .perform(cookie == null ? request : request.cookie(cookie))
                .andReturn()
                .getResponse();
        String cacheControl = response.getHeader("Cache-Control");
        if (cacheControl == null || !cacheControl.contains("no-store")) {
          storable.add(path + " " + response.getStatus() + " " + cacheControl);
        }
      }
    }

    assertThat(paths).hasSizeGreaterThan(100);
    assertThat(storable)
        .allMatch(entry -> PUBLIC_DOCUMENTS.contains(entry.substring(0, entry.indexOf(' '))));
  }
}
