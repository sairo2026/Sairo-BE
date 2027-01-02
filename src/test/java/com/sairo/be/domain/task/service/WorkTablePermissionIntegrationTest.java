package com.sairo.be.domain.task.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoles;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class WorkTablePermissionIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private PlatformTransactionManager transactions;

  private JsonNode done(MockHttpServletRequestBuilder request) throws Exception {
    MvcResult result = mockMvc.perform(request).andReturn();
    assertThat(result.getResponse().getStatus())
        .as(result.getRequest().getRequestURI() + " " + result.getResponse().getContentAsString())
        .isBetween(200, 299);
    return result.getResponse().getContentAsString().isEmpty()
        ? null
        : AuthFlowSupport.json(result);
  }

  private static MockHttpServletRequestBuilder at(
      MockHttpServletRequestBuilder request, long version) {
    return request.header("If-Match", String.valueOf(version));
  }

  @Test
  void 회원_역할은_권한_목록만으로_더해진_표를_모두_읽고_쓴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = createCustomer(cookie, "권한 고객", "010-1111-2222", owner.membership().getId());

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              RuntimeRoles roles = new RuntimeRoles(jdbcTemplate);
              roles.create();
              roles.allowEverythingExceptWork(RuntimeRoles.MEMBER);
              roles.act(RuntimeRoles.MEMBER);
              try {
                quickRecords(cookie, customer);
                personalRecords(cookie, customer);
                inquiries(cookie, customer);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
  }

  private void quickRecords(Cookie cookie, long customer) throws Exception {
    String defaults =
        "{\"dataSource\":\"전화 문의\",\"processingBasis\":\"CONTRACT_PERFORMANCE\","
            + "\"dataPurpose\":\"매물 상담\",\"retentionMonths\":12}";
    done(jsonPutAs("/api/quick-records/customer-defaults", defaults, cookie, null));
    done(jsonPutAs("/api/quick-records/customer-defaults", defaults, cookie, 1));
    for (String name : List.of("빠른 고객", "한 번 더 빠른 고객")) {
      long quick =
          done(onceAs("/api/quick-records/customers", "{\"name\":\"" + name + "\"}", cookie))
              .get("customerId")
              .longValue();
      mergeCustomers(cookie, customer, quick);
    }
    JsonNode records = done(authedGet("/api/quick-records", cookie)).get("items");
    assertThat(records).hasSize(1);
    assertThat(records.get(0).get("targetId").longValue()).isEqualTo(customer);
    done(
        jsonPostAs(
            "/api/quick-records/" + records.get(0).get("quickRecordId").longValue() + "/complete",
            "",
            cookie));
  }

  private void inquiries(Cookie cookie, long customer) throws Exception {
    String url = "/api/customers/" + customer;
    long inquiry =
        done(onceAs(url + "/inquiries", "{\"role\":\"OWNER\"}", cookie))
            .get("inquiryId")
            .longValue();
    done(jsonPatchAs(url + "/inquiries/" + inquiry, "{\"status\":\"CONTACTED\"}", cookie, 1));
    assertThat(done(authedGet(url + "/inquiries/" + inquiry + "/history", cookie)).get("items"))
        .hasSize(1);
    String hours = "{\"windows\":[{\"day\":\"MON\",\"from\":\"10:00\",\"to\":\"12:00\"}]}";
    done(jsonPutAs(url + "/contact-hours", hours, cookie, null));
    done(jsonPutAs(url + "/contact-hours", hours, cookie, 1));
  }

  private void personalRecords(Cookie cookie, long customer) throws Exception {
    String preference = "/api/view-preferences/customers.table";
    done(jsonPutAs(preference, "{\"value\":{\"columns\":[\"name\"]}}", cookie, null));
    done(jsonPutAs(preference, "{\"value\":{\"columns\":[\"phone\"]}}", cookie, 1));
    done(at(deleteAs(preference, cookie), 2));
    done(
        jsonPostAs(
            "/api/home/recent",
            "{\"targetType\":\"CUSTOMER\",\"targetId\":" + customer + "}",
            cookie));
    assertThat(done(authedGet("/api/home/overview", cookie)).at("/recent/items")).hasSize(1);
  }
}
