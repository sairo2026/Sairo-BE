package com.sairo.be.domain.task.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoles;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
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
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    Cookie agentCookie = cookieOf(agent);
    long me = owner.membership().getId();
    long other = agent.membership().getId();
    long customer = createCustomer(cookie, "권한 고객", "010-1111-2222", me);

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              RuntimeRoles roles = new RuntimeRoles(jdbcTemplate);
              roles.create();
              roles.allowEverythingExceptWork(RuntimeRoles.MEMBER);
              roles.act(RuntimeRoles.MEMBER);
              try {
                done(
                    jsonPatchAs(
                        "/api/customers/" + customer,
                        "{\"memo\":\"새 메모\"}",
                        cookie,
                        customerVersion(customer)));
                assertThat(
                        done(authedGet(
                                "/api/work/changes?targetType=CUSTOMER&targetId=" + customer,
                                cookie))
                            .get("items"))
                    .hasSize(1);
                quickRecords(cookie);
                personalRecords(cookie, customer);
                inquiries(cookie, customer);
                openTasks(cookie, agentCookie);
                delegations(cookie, customer, me, other);
                scopeSettings(cookie, other);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
  }

  private void quickRecords(Cookie cookie) throws Exception {
    String defaults =
        "{\"dataSource\":\"전화 문의\",\"processingBasis\":\"CONTRACT_PERFORMANCE\","
            + "\"dataPurpose\":\"매물 상담\",\"retentionMonths\":12}";
    done(jsonPutAs("/api/quick-records/customer-defaults", defaults, cookie, null));
    done(jsonPutAs("/api/quick-records/customer-defaults", defaults, cookie, 1));
    done(jsonPostAs("/api/quick-records/customers", "{\"name\":\"빠른 고객\"}", cookie));
    JsonNode records = done(authedGet("/api/quick-records", cookie)).get("items");
    assertThat(records).hasSize(1);
    done(
        jsonPostAs(
            "/api/quick-records/" + records.get(0).get("quickRecordId").longValue() + "/complete",
            "",
            cookie));
  }

  private void inquiries(Cookie cookie, long customer) throws Exception {
    String url = "/api/customers/" + customer;
    long inquiry =
        done(jsonPostAs(url + "/inquiries", "{\"role\":\"OWNER\"}", cookie))
            .get("inquiryId")
            .longValue();
    done(jsonPatchAs(url + "/inquiries/" + inquiry, "{\"status\":\"CONTACTED\"}", cookie, 1));
    assertThat(done(authedGet(url + "/inquiries/" + inquiry + "/history", cookie)).get("items"))
        .hasSize(1);
    String hours = "{\"windows\":[{\"day\":\"MON\",\"from\":\"10:00\",\"to\":\"12:00\"}]}";
    done(jsonPutAs(url + "/contact-hours", hours, cookie, null));
    done(jsonPutAs(url + "/contact-hours", hours, cookie, 1));
  }

  private void openTasks(Cookie cookie, Cookie agent) throws Exception {
    long task =
        done(jsonPostAs(
                "/api/tasks/open", "{\"title\":\"올린 업무\",\"dueDate\":\"2027-01-10\"}", cookie))
            .get("taskId")
            .longValue();
    String url = "/api/tasks/" + task;
    assertThat(done(authedGet("/api/tasks/open", agent)).get("items")).hasSize(1);
    done(at(jsonPostAs(url + "/take", "", agent), 1));
    done(at(jsonPostAs(url + "/put-back", "", agent), 2));
    done(at(deleteAs(url + "/open", cookie), 3));
  }

  private void delegations(Cookie cookie, long customer, long from, long to) throws Exception {
    long delegation =
        done(jsonPostAs(
                "/api/work/handover/transfer",
                "{\"fromMembershipId\":"
                    + from
                    + ",\"toMembershipId\":"
                    + to
                    + ",\"mode\":\"LEAVE\",\"returnOn\":\""
                    + TimeRules.displayDate(Instant.now()).plusDays(5)
                    + "\",\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":"
                    + customer
                    + ",\"version\":"
                    + customerVersion(customer)
                    + "}]}",
                cookie))
            .get("delegationId")
            .longValue();
    assertThat(done(authedGet("/api/work/handover/delegations", cookie)).get("items")).hasSize(1);
    done(jsonPostAs("/api/work/handover/delegations/" + delegation + "/return", "", cookie));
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

  private void scopeSettings(Cookie cookie, long agent) throws Exception {
    String url = "/api/offices/current/record-scope";
    done(
        jsonPutAs(
            url,
            "{\"staffScope\":\"ASSIGNED_AND_SHARED\",\"members\":[{\"membershipId\":"
                + agent
                + ",\"staffScope\":\"ALL\"}]}",
            cookie,
            1));
    done(jsonPutAs(url, "{\"staffScope\":\"ALL\",\"members\":[]}", cookie, 2));
    done(authedGet(url, cookie));
  }
}
