package com.sairo.be.domain.property.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class PropertyPageNamesIntegrationTest extends VisitOutcomeTestBase {

  @Test
  void 끝_쪽은_보관한_소유자까지_정한_순서로_보여_주고_다른_사무소_이름이_없다() throws Exception {
    SelectionFixture mine = confirmed();
    SelectionFixture other = confirmed();
    fill(mine, "가");
    fill(other, "나");

    for (SelectionFixture fixture : List.of(mine, other)) {
      long office = fixture.base().owner().office().getId();
      String mark = fixture == mine ? "가" : "나";

      JsonNode properties = ok(lastPage(fixture.cookie()));
      int named = 0;
      for (JsonNode item : properties.get("items")) {
        long property = item.get("propertyId").longValue();
        assertThat(texts(item.get("ownerNames"))).isEqualTo(partyNames(office, property, "OWNER"));
        assertThat(texts(item.get("occupantNames")))
            .isEqualTo(partyNames(office, property, "OCCUPANT"));
        if (item.get("name").stringValue().startsWith("나눔 ")) {
          named++;
          assertThat(texts(item.get("ownerNames"))).hasSize(2).allMatch(n -> n.startsWith(mark));
          assertThat(texts(item.get("occupantNames"))).hasSize(1);
        }
      }
      assertThat(named).isGreaterThanOrEqualTo(10);
    }
  }

  private void fill(SelectionFixture fixture, String mark) throws Exception {
    long office = fixture.base().owner().office().getId();
    long membership = fixture.base().owner().membership().getId();
    long category = categoryIdOf("APARTMENT");
    long archived = insertCustomer(office, membership, mark + "보관");
    long occupant = insertCustomer(office, membership, mark + "점유");
    for (int n = 1; n <= 12; n++) {
      long property = createProperty(fixture.cookie(), "나눔 " + n, category);
      long owner = insertCustomer(office, membership, mark + "소유 " + n);
      linkOwnerOccupant(office, property, owner, "OWNER", "2026-01-01");
      linkOwnerOccupant(office, property, archived, "OWNER", "2026-02-01");
      linkOwnerOccupant(office, property, occupant, "OCCUPANT", "2026-01-01");
    }
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);
  }

  private List<String> partyNames(long office, long property, String role) {
    return jdbcTemplate.queryForList(
        "SELECT cu.name FROM property_owner_occupant oo JOIN customer cu ON cu.id = oo.customer_id"
            + " AND cu.office_id = oo.office_id WHERE oo.office_id = ? AND oo.property_id = ?"
            + " AND oo.role = ? AND oo.start_date <= current_date"
            + " AND (oo.end_date IS NULL OR oo.end_date >= current_date)"
            + " ORDER BY oo.start_date DESC, oo.id",
        String.class,
        office,
        property,
        role);
  }

  private static List<String> texts(JsonNode values) {
    List<String> texts = new ArrayList<>();
    values.forEach(value -> texts.add(value.stringValue()));
    return texts;
  }

  private MockHttpServletRequestBuilder lastPage(Cookie cookie) {
    return jsonPostAs("/api/properties/slice", "{\"criteria\":{},\"edge\":\"LAST\"}", cookie);
  }

  private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }
}
