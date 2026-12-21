package com.sairo.be.global.security.access;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CountJobWriteRestrictionTest {

  @Test
  void 읽기_전용_제한_중에도_건수_작업_접수와_취소는_허용한다() {
    for (String kind : new String[] {"customers", "properties"}) {
      assertThat(
              OfficeWriteRestrictionInterceptor.isRestrictedPath(
                  "POST", "/api/" + kind + "/count-jobs"))
          .isFalse();
      assertThat(
              OfficeWriteRestrictionInterceptor.isRestrictedPath(
                  "DELETE", "/api/" + kind + "/count-jobs/abc"))
          .isFalse();
    }
  }

  @Test
  void 같은_자원의_다른_쓰기는_계속_제한한다() {
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("DELETE", "/api/customers/1"))
        .isTrue();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/customers"))
        .isTrue();
    assertThat(
            OfficeWriteRestrictionInterceptor.isRestrictedPath(
                "DELETE", "/api/customers/count-jobs/abc/extra"))
        .isTrue();
  }
}
