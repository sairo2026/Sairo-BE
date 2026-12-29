package com.sairo.be.global.security.scope;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.security.access.AccessInterceptor;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.scope.RecordScopeRules.Handling;
import com.sairo.be.global.security.scope.RecordScopeRules.Rule;
import com.sairo.be.support.IntegrationTest;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@IntegrationTest
class RecordScopeRouteIntegrationTest {

  @Autowired
  @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping handlerMapping;

  @Test
  void 직원이_쓸_수_있는_모든_경로가_업무_범위로_분류돼_있다() {
    var staffRoutes = new TreeSet<String>();
    var allRoutes = new TreeSet<String>();
    var unmethodical = new TreeSet<String>();
    for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
      var patterns = entry.getKey().getPathPatternsCondition();
      if (patterns == null
          || !entry.getValue().getBeanType().getPackageName().startsWith("com.sairo.be")) {
        continue;
      }
      var annotation = AccessInterceptor.findAnnotation(entry.getValue());
      AccessPermission access = annotation == null ? null : annotation.value();
      var methods = entry.getKey().getMethodsCondition().getMethods();
      if (methods.isEmpty() && access != null && access.requiresApprovedMembership()) {
        unmethodical.addAll(patterns.getPatternValues());
      }
      for (RequestMethod method : methods) {
        for (String pattern : patterns.getPatternValues()) {
          if (pattern.startsWith("/api/probe/")) {
            continue;
          }
          String route = method + " " + pattern;
          allRoutes.add(route);
          if (access != null
              && access.requiresApprovedMembership()
              && access != AccessPermission.OWNER) {
            staffRoutes.add(route);
          }
        }
      }
    }
    var missing = new TreeSet<>(staffRoutes);
    missing.removeAll(RecordScopeRules.classified());
    var stale = new TreeSet<>(RecordScopeRules.classified());
    stale.removeAll(allRoutes);

    assertThat(unmethodical).as("방식이 정해지지 않은 직원 경로").isEmpty();
    assertThat(missing).as("업무 범위가 정해지지 않은 직원 경로").isEmpty();
    assertThat(stale).as("실제로 없는 경로").isEmpty();
  }

  @Test
  void 번호가_든_경로는_기록을_확인하거나_막거나_번호가_업무_기록이_아니어야_한다() {
    var unchecked = new TreeSet<String>();
    for (String route : RecordScopeRules.classified()) {
      String[] parts = route.split(" ", 2);
      Rule rule = RecordScopeRules.find(parts[0], parts[1]).orElseThrow();
      if (rule.handling() == Handling.RECORD || rule.handling() == Handling.LINKED_RECORD) {
        assertThat(rule.source()).as(route).isNotNull();
        assertThat(rule.level()).as(route).isNotNull();
      } else if (rule.handling() == Handling.FILTERED && parts[1].contains("{")) {
        unchecked.add(route);
      } else if (rule.handling() == Handling.NOT_APPLICABLE) {
        assertThat(parts[1])
            .as(route)
            .doesNotContain("customers/", "properties/", "contracts/", "coordinations/", "tasks/");
      }
    }
    assertThat(unchecked).containsExactly("POST /api/visit-reviews/{reviewId}/disputes");
  }
}
