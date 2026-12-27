package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.Seek;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class PropertyNameSeekIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private JdbcClient jdbcClient;

  @Test
  void 이름이_같은_경계의_양방향과_마지막_쪽은_사무소와_검색_보관_필터를_지킨다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    for (var staff : List.of(owner, other)) {
      jdbcTemplate.update(
          """
          INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                                managing_membership_id, registration_stage, deleted_at)
          SELECT ?, ?, CASE WHEN g <= 24 THEN 'Abc' WHEN g > 186 THEN '한글' ELSE '공통 이름' END,
                 CASE WHEN g % 7 = 0 THEN '제외' ELSE '대상' END, 'VACANT', ?, 'ACTIVE',
                 CASE WHEN g % 2 = 0 THEN now() END
          FROM generate_series(1, 210) g
          """,
          staff.office().getId(), categoryIdOf("APARTMENT"), staff.membership().getId());
    }
    for (boolean descending : List.of(false, true)) {
      var sort = new ListSort("p.name", descending);
      for (boolean archived : List.of(false, true)) {
        for (String keyword : new String[] {null, "대상"}) {
          var filter =
              new PropertyReadRepository.ListFilter(
                  keyword, null, null, null, null, null, null, null, null, null, archived, sort,
                  null);
          // 검색 결과를 전부 모으는 경로와 상한을 넘어 정렬 색인에서 읽는 경로를 모두 비교한다.
          for (int probe : List.of(0, 5000)) {
            var repository = new PropertyReadRepository(jdbcClient, probe);
            var rows = repository.findListRows(office, filter, 250, 0);
            assertThat(rows).hasSizeGreaterThan(75);
            assertThat(repository.findSeekRows(office, filter, 26, new Seek(sort, true, null)))
                .containsExactlyElementsOf(rows.reversed().subList(0, 26));
            for (int i : List.of(0, 24, 49, rows.size() - 1)) {
              var anchor = rows.get(i);
              for (boolean before : List.of(false, true)) {
                var position = new Seek.Position(before, anchor.name(), anchor.propertyId());
                var expected =
                    before
                        ? rows.subList(Math.max(0, i - 26), i).reversed()
                        : rows.subList(i + 1, Math.min(i + 27, rows.size()));
                assertThat(
                        repository.findSeekRows(
                            office, filter, 26, new Seek(sort, before, position)))
                    .as(
                        "desc=%s archived=%s keyword=%s probe=%d i=%d before=%s",
                        descending, archived, keyword, probe, i, before)
                    .containsExactlyElementsOf(expected);
              }
            }
          }
        }
      }
    }
  }
}
