package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.Seek;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class CustomerKeywordMergeAndPrefixIntegrationTest extends CustomerIntegrationTestBase {

  private static final List<String> KEYWORDS =
      List.of("대상", "병합", "아래", "거꾸로", "순환", "보관", "깊은", "0001", "없는검색어");

  @Autowired private JdbcClient jdbcClient;

  @Test
  void 미리보기는_중복_키를_한번만_찾고_병합과_보관을_거른_뒤_이름별_상한을_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long primary = insertCustomer(office, manager, "대표");
    long child = insertCustomer(office, manager, "검색 대상");
    mergeRow(primary, child, manager);
    long archived = insertCustomer(office, manager, "검색대상");
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);
    insertCustomer(other.office().getId(), other.membership().getId(), "검색대상");
    long first = insertCustomer(office, manager, "검색 대상");
    long second = insertCustomer(office, manager, "다른 대상");
    long third = insertCustomer(office, manager, "검색대상");
    insertCustomer(office, manager, "검색대상");
    var repository = new CustomerImportRepository(jdbcClient);
    var keys = List.of("다른대상", "검색대상", "검색대상", "없는대상");
    var rows = repository.findMatchCandidates(office, keys, 2);
    assertThat(rows)
        .extracting(CustomerImportRepository.MatchRow::customerId)
        .containsExactly(first, second, third);
    assertThat(repository.findMatchCandidates(office, keys, 2, true)).isEqualTo(rows);
    assertThat(repository.findMatchCandidates(office, keys, 0)).isEmpty();
  }

  @Test
  void 검색_커서의_앞뒤와_끝에서_동일시각과_병합_결과를_버리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long rootId = insertCustomer(office, manager, "연결 대표");
    long first = insertCustomer(office, manager, "대상 12");
    long mid = insertCustomer(office, manager, "대상 12");
    long last = insertCustomer(office, manager, "대상 12");
    for (int i = 0; i < 8; i++) insertCustomer(office, manager, "제외");
    long child = insertCustomer(office, manager, "대상 12");
    mergeRow(rootId, child, manager);
    long archived = insertCustomer(office, manager, "대상 12");
    jdbcTemplate.update(
        "UPDATE customer SET deleted_at = now() WHERE id IN (?,?)", archived, child);
    jdbcTemplate.update(
        "UPDATE customer SET phone=NULL, secondary_phone=NULL, updated_at=now() WHERE office_id=?",
        office);
    var other = newStaff(OfficeMembershipRole.OWNER);
    insertCustomer(other.office().getId(), other.membership().getId(), "대상 12");
    LocalDate day = LocalDate.of(2026, 12, 27);
    var filter = new CustomerReadRepository.ListFilter("대상 12", null, false, null);
    for (long budget : List.of(0L, 2L, 2000L)) {
      var repo = new CustomerReadRepository(jdbcClient, 50000, 20000, 20000, budget);
      var front =
          repo.findSeekRows(office, filter, day, 2, Seek.of(null, "c.updated_at", false, null));
      assertThat(ids(front)).containsExactly(last, mid);
      var timestamp = front.get(1).updatedAt();
      var next = Seek.of(null, "c.updated_at", false, new Seek.Position(false, timestamp, mid));
      var prev = Seek.of(null, "c.updated_at", true, new Seek.Position(true, timestamp, first));
      assertThat(ids(repo.findSeekRows(office, filter, day, 2, next)))
          .containsExactly(first, rootId);
      assertThat(ids(repo.findSeekRows(office, filter, day, 2, prev))).containsExactly(mid, last);
      assertThat(
              ids(
                  repo.findSeekRows(
                      office, filter, day, 2, Seek.of(null, "c.updated_at", true, null))))
          .containsExactly(rootId, first);
      assertThat(
              repo.findSeekRows(
                  office,
                  filter,
                  day,
                  2,
                  Seek.of(
                      null, "c.updated_at", false, new Seek.Position(false, timestamp, rootId))))
          .isEmpty();
    }
  }

  @Test
  void 대형_숫자_후보에서_이름의_특수문자와_대소문자를_검사하고_두_전화번호를_검색한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long exact = insertCustomer(office, manager, "고객 A%_\\ 00981 이름");
    long primary = insertCustomer(office, manager, "기본 번호");
    long secondary = insertCustomer(office, manager, "보조 번호");
    long root = insertCustomer(office, manager, "병합 대표");
    long leaf = insertCustomer(office, manager, "a%_\\ 00981");
    mergeRow(root, leaf, manager);
    insertCustomer(office, manager, "고객 Axx\\ 00981 이름");
    insertCustomer(office, manager, "고객 A%_ 00981 이름");
    jdbcTemplate.update("UPDATE customer SET phone = '00981' WHERE id = ?", primary);
    jdbcTemplate.update("UPDATE customer SET secondary_phone = '00-98 1' WHERE id = ?", secondary);

    var large = new CustomerReadRepository(jdbcClient, 100, 20_000, -1, 0);
    var filter = new CustomerReadRepository.ListFilter("a%_\\ 00981", null, false, null);
    var expected = large.findKeywordPage(office, filter, 10, 0);
    assertThat(ids(expected.rows())).containsExactlyInAnyOrder(exact, primary, secondary, root);
    assertThat(large.countListBounded(office, filter, 10)).isEqualTo(4);
    assertThat(large.countListBounded(office, filter, 2)).isEqualTo(3);
    assertThat(ids(large.findKeywordSlice(office, filter, 10, 0))).isEqualTo(ids(expected.rows()));
    var page = large.findKeywordPageBounded(office, filter, 2, 1);
    assertThat(ids(page.rows())).isEqualTo(window(ids(expected.rows()), 1, 2));
    assertThat(page.total()).isEqualTo(expected.total());
  }

  @Test
  void 대형_사무소의_희소_검색은_삭제된_병합_멤버를_포함하고_대표를_한번만_센다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    String keyword = "희소고객 735091";
    long root = insertCustomer(office, manager, "대표");
    long middle = insertCustomer(office, manager, "중간");
    long leaf = insertCustomer(office, manager, "병합된 보조 번호");
    long both = insertCustomer(office, manager, keyword);
    long child = insertCustomer(office, manager, keyword);
    long direct = insertCustomer(office, manager, "기본 번호");
    long archived = insertCustomer(office, manager, keyword);
    insertCustomer(other.office().getId(), other.membership().getId(), keyword);
    mergeRow(middle, leaf, manager);
    mergeRow(root, middle, manager);
    mergeRow(both, child, manager);
    jdbcTemplate.update("UPDATE customer SET secondary_phone = '73-50 91' WHERE id = ?", leaf);
    jdbcTemplate.update("UPDATE customer SET phone = '735-091' WHERE id = ?", direct);
    jdbcTemplate.update(
        "UPDATE customer SET deleted_at = now() WHERE id IN (?, ?)", leaf, archived);

    var filter = new CustomerReadRepository.ListFilter(keyword, null, false, null);
    var large = new CustomerReadRepository(jdbcClient, 100, 20_000, -1, 0);
    List<Long> expected = oracle(office, keyword, false, true);
    assertThat(expected).containsExactlyInAnyOrder(root, both, direct);
    assertThat(large.countListBounded(office, filter, 3)).isEqualTo(3);
    assertThat(large.countListBounded(office, filter, 1)).isEqualTo(2);
    assertThat(ids(large.findKeywordSlice(office, filter, 10, 0))).isEqualTo(expected);
    var page = large.findKeywordPageBounded(office, filter, 1, 1);
    assertThat(ids(page.rows())).isEqualTo(window(expected, 1, 1));
    assertThat(page.total()).isEqualTo(expected.size());
    assertThat(large.countList(office, filter)).isEqualTo(expected.size());

    // 직접 일치만으로 상한을 넘겨도 정렬 후속 조회에서 병합 대표가 빠지지 않는다.
    var capped = new CustomerReadRepository(jdbcClient, 1, 20_000, -1, 0);
    assertThat(ids(capped.findKeywordSlice(office, filter, 10, 0))).isEqualTo(expected);
    assertThat(capped.findKeywordPageBounded(office, filter, 1, 0).total()).isEqualTo(2);
  }

  @Test
  void 기타_역할_상한_건수는_병합된_고객의_이름_원문과_보조_전화_및_역할을_확인한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long byName = insertCustomer(office, manager, "이름 대표");
    long leaf = insertCustomer(office, manager, "A%_\\ 00981");
    long byPhone = insertCustomer(office, manager, "전화 대표");
    long phone = insertCustomer(office, manager, "이전 고객");
    long near = insertCustomer(office, manager, "다른 대표");
    long wildcard = insertCustomer(office, manager, "Axx\\ 00981");
    mergeRow(byName, leaf, manager);
    mergeRow(byPhone, phone, manager);
    mergeRow(near, wildcard, manager);
    jdbcTemplate.update(
        "UPDATE customer SET secondary_phone = '00-98 1', deleted_at = now() WHERE id = ?", phone);
    insertCustomer(other.office().getId(), other.membership().getId(), "A%_\\ 00981");

    var repository = new CustomerReadRepository(jdbcClient);
    var filter = new CustomerReadRepository.ListFilter("a%_\\ 00981", "OTHER", false, null);
    assertThat(repository.countListBounded(office, filter, 10)).isEqualTo(2);
    assertThat(repository.countListBounded(office, filter, 0)).isEqualTo(1);
    assertThat(repository.countListBounded(other.office().getId(), filter, 10)).isEqualTo(1);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')", leaf);
    assertThat(repository.countListBounded(office, filter, 10)).isEqualTo(1);
    assertThat(repository.countList(office, filter)).isEqualTo(1);
  }

  @Test
  void 중형_사무소의_병합_검색은_여러_단계의_하위_번호와_이름을_대표로_한번만_반환한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long root = insertCustomer(office, manager, "대표");
    long middle = insertCustomer(office, manager, "중간");
    long leaf = insertCustomer(office, manager, "연결목록");
    long direct = insertCustomer(office, manager, "연결목록 19999");
    mergeRow(middle, leaf, manager);
    mergeRow(root, middle, manager);
    jdbcTemplate.update("UPDATE customer SET secondary_phone = '01-999 9' WHERE id = ?", leaf);
    insertCustomer(other.office().getId(), other.membership().getId(), "연결목록 19999");

    var scoped = new CustomerReadRepository(jdbcClient, 100, 20_000, 20_000, 0);
    var indexed = new CustomerReadRepository(jdbcClient, 100, 20_000, -1, 0);
    for (String keyword : List.of("연결목록", "연결목록 19999", "없는이름 19999")) {
      var filter = new CustomerReadRepository.ListFilter(keyword, null, false, null);
      List<Long> expected = oracle(office, keyword, false, true);
      assertThat(expected).contains(root).doesNotContain(middle, leaf).doesNotHaveDuplicates();
      if (keyword.startsWith("연결목록")) {
        assertThat(expected).contains(direct);
      }
      assertThat(ids(scoped.findKeywordSlice(office, filter, 10, 0))).isEqualTo(expected);
      assertThat(ids(indexed.findKeywordSlice(office, filter, 10, 0))).isEqualTo(expected);
      assertThat(scoped.countList(office, filter)).isEqualTo(expected.size());
      var page = scoped.findKeywordPageBounded(office, filter, 1, 1);
      assertThat(ids(page.rows())).isEqualTo(window(expected, 1, 1));
      assertThat(page.total()).isEqualTo(expected.size());
    }
  }

  @Test
  void 중형_검색의_전화_조각은_기본과_보조_번호를_이어붙이거나_순서를_바꾸지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long byName = insertCustomer(office, manager, "Case 00981");
    long primary = insertCustomer(office, manager, "연락처");
    long secondary = insertCustomer(office, manager, "보조 연락처");
    long split = insertCustomer(office, manager, "나뉜 조각");
    long reversed = insertCustomer(office, manager, "순서 변경");
    jdbcTemplate.update("UPDATE customer SET phone = '00-98 1' WHERE id = ?", primary);
    jdbcTemplate.update("UPDATE customer SET secondary_phone = '00-981' WHERE id = ?", secondary);
    jdbcTemplate.update(
        "UPDATE customer SET phone = '009', secondary_phone = '81' WHERE id = ?", split);
    jdbcTemplate.update("UPDATE customer SET phone = '81-900' WHERE id = ?", reversed);

    var scoped = new CustomerReadRepository(jdbcClient, 100, 20_000, 20_000, 0);
    var filter = new CustomerReadRepository.ListFilter("case 00981", null, false, null);
    List<Long> expected = oracle(office, filter.keyword(), false, true);
    assertThat(expected).containsExactlyInAnyOrder(byName, primary, secondary);
    var defaultProbe = new CustomerReadRepository(jdbcClient);
    assertThat(ids(defaultProbe.findKeywordSlice(office, filter, 2, 1)))
        .isEqualTo(window(expected, 1, 2));
    assertThat(defaultProbe.countListBounded(office, filter, 1)).isEqualTo(2);
    assertThat(defaultProbe.countListBounded(office, filter, 10)).isEqualTo(expected.size());
    assertThat(ids(scoped.findKeywordSlice(office, filter, 10, 0))).isEqualTo(expected);
    var page = scoped.findKeywordPageBounded(office, filter, 1, 1);
    assertThat(ids(page.rows())).isEqualTo(window(expected, 1, 1));
    assertThat(page.total()).isEqualTo(expected.size());
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", primary);
    jdbcTemplate.update("UPDATE customer SET secondary_phone = NULL WHERE id = ?", secondary);
    assertThat(ids(scoped.findKeywordSlice(office, filter, 10, 0))).containsExactly(byName);
    assertThat(defaultProbe.countListBounded(office, filter, 10)).isEqualTo(1);
  }

  @Test
  void 전화번호_검색은_구분자가_있는_보조_번호와_병합_고객에도_같은_결과를_낸다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long root = insertCustomer(office, manager, "대표");
    long member = insertCustomer(office, manager, "병합된 고객");
    long multilingual = insertCustomer(office, manager, "다국어 번호");
    long nearMatch = insertCustomer(office, manager, "다른 번호");
    long foreign = insertCustomer(other.office().getId(), other.membership().getId(), "다른 사무소");
    jdbcTemplate.update(
        "UPDATE customer SET secondary_phone = '+82 (10) 70-5 0' WHERE id IN (?, ?)",
        member,
        foreign);
    jdbcTemplate.update("UPDATE customer SET phone = '70-4-5 0' WHERE id = ?", nearMatch);
    jdbcTemplate.update("UPDATE customer SET phone = '7６0-50' WHERE id = ?", multilingual);
    mergeRow(root, member, manager);

    var repository = new CustomerReadRepository(jdbcClient);
    var filter = new CustomerReadRepository.ListFilter("번호 7050", null, false, null);
    List<Long> expected = oracle(office, filter.keyword(), false, true);
    assertThat(expected).contains(root).doesNotContain(member, foreign, nearMatch);
    assertThat(ids(repository.findKeywordSlice(office, filter, 10, 0))).isEqualTo(expected);
    assertThat(ids(repository.findKeywordPage(office, filter, 10, 0).rows())).isEqualTo(expected);
    assertThat(repository.countList(office, filter)).isEqualTo(expected.size());
  }

  @Test
  void 중형_한_자리_상한_건수는_원본과_병합_대표를_한_번씩만_센다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long byName = insertCustomer(office, manager, "Case 0");
    long byPhone = insertCustomer(office, manager, "기본");
    long bySecondary = insertCustomer(office, manager, "보조");
    long root = insertCustomer(office, manager, "대표");
    long member = insertCustomer(office, manager, "병합 원본");
    long archived = insertCustomer(office, manager, "Case 0");
    insertCustomer(other.office().getId(), other.membership().getId(), "Case 0");
    jdbcTemplate.update(
        "UPDATE customer SET phone = NULL, secondary_phone = NULL WHERE office_id = ?", office);
    jdbcTemplate.update("UPDATE customer SET phone = '12-03' WHERE id = ?", byPhone);
    jdbcTemplate.update(
        "UPDATE customer SET secondary_phone = '34 05' WHERE id IN (?, ?)", bySecondary, member);
    jdbcTemplate.update(
        "UPDATE customer SET deleted_at = now() WHERE id IN (?, ?)", archived, member);
    mergeRow(root, member, manager);

    var filter = new CustomerReadRepository.ListFilter("case 0", null, false, null);
    var small = new CustomerReadRepository(jdbcClient, 100, 20_000, 20_000, 0);
    var large = new CustomerReadRepository(jdbcClient, 100, 20_000, -1, 0);
    var expected = oracle(office, filter.keyword(), false, true);
    assertThat(expected).containsExactlyInAnyOrder(byName, byPhone, bySecondary, root);
    for (int limit : List.of(0, 1, 2, 3, 4, 10_000)) {
      long probe = Math.min(limit + 1, expected.size());
      assertThat(small.countListBounded(office, filter, limit)).isEqualTo(probe);
      assertThat(large.countListBounded(office, filter, limit)).isEqualTo(probe);
    }
    jdbcTemplate.update("UPDATE customer SET name = 'Case 0' WHERE id = ?", root);
    assertThat(small.countListBounded(office, filter, 10)).isEqualTo(4);
    jdbcTemplate.update("UPDATE customer SET secondary_phone = NULL WHERE id = ?", bySecondary);
    assertThat(small.countListBounded(office, filter, 10)).isEqualTo(3);
    assertThat(small.countListBounded(other.office().getId(), filter, 10)).isEqualTo(1);
  }

  @Test
  void 한_자리_정확_건수는_원본_전화와_이름_병합_파기_사무소_변경을_반영한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long root = insertCustomer(office, manager, "대표");
    long member = insertCustomer(office, manager, "병합 고객");
    long direct = insertCustomer(office, manager, "특정 8");
    long foreign = insertCustomer(other.office().getId(), other.membership().getId(), "특정 8");
    jdbcTemplate.update(
        "UPDATE customer SET phone = '02-506', secondary_phone = NULL WHERE id IN (?, ?, ?, ?)",
        root,
        member,
        direct,
        foreign);
    jdbcTemplate.update(
        "UPDATE customer SET secondary_phone = '+82 (05)', deleted_at = now() WHERE id = ?",
        member);
    mergeRow(root, member, manager);

    var repository = new CustomerReadRepository(jdbcClient);
    var active = new CustomerReadRepository.ListFilter("특정 8", null, false, null);
    var archived = new CustomerReadRepository.ListFilter("특정 8", null, true, null);
    assertThat(oracle(office, active.keyword(), false, true))
        .containsExactlyInAnyOrder(root, direct);
    assertThat(repository.countList(office, active)).isEqualTo(2);
    assertThat(repository.countList(office, archived)).isZero();
    assertThat(repository.countList(other.office().getId(), active)).isEqualTo(1);
    var page = repository.findKeywordPage(office, active, 1, 1);
    assertThat(ids(page.rows()))
        .isEqualTo(window(oracle(office, active.keyword(), false, true), 1, 1));
    assertThat(page.total()).isEqualTo(2);
    var beyondEnd = repository.findKeywordPage(office, active, 1, 2);
    assertThat(beyondEnd.rows()).isEmpty();
    assertThat(beyondEnd.total()).isEqualTo(2);
    assertThat(ids(repository.findKeywordPage(other.office().getId(), active, 10, 0).rows()))
        .containsExactly(foreign);

    jdbcTemplate.update("UPDATE customer SET phone = '021-820', name = '특정 8' WHERE id = ?", root);
    assertThat(repository.countList(office, active)).isEqualTo(2);
    jdbcTemplate.update("UPDATE customer SET name = '파기 고객', phone = NULL WHERE id = ?", root);
    assertThat(repository.countList(office, active)).isEqualTo(2);
    jdbcTemplate.update(
        "UPDATE customer SET office_id = ?, managing_membership_id = ? WHERE id = ?",
        other.office().getId(),
        other.membership().getId(),
        member);
    assertThat(repository.countList(office, active)).isEqualTo(1);
    assertThat(repository.countList(other.office().getId(), archived)).isZero();
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", direct);
    assertThat(repository.countList(office, active)).isZero();
    assertThat(repository.countList(office, archived)).isEqualTo(1);
    var archivedPage = repository.findKeywordPage(office, archived, 10, 0);
    assertThat(ids(archivedPage.rows())).containsExactly(direct);
    assertThat(archivedPage.total()).isEqualTo(1);
    jdbcTemplate.update("DELETE FROM customer WHERE id = ?", direct);
    assertThat(repository.countList(office, archived)).isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer_exact_search_row WHERE id = ?", Long.class, direct))
        .isZero();

    long replacement = insertCustomer(office, manager, "다른 병합 원본");
    jdbcTemplate.update(
        "UPDATE customer_merge_log SET merged_customer_id = ? WHERE merged_customer_id = ?",
        replacement,
        member);
    assertThat(repository.countList(other.office().getId(), archived)).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT merged_member FROM customer_exact_search_row WHERE id = ?",
                Boolean.class,
                replacement))
        .isTrue();
    jdbcTemplate.update("DELETE FROM customer_merge_log WHERE merged_customer_id = ?", replacement);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT merged_member FROM customer_exact_search_row WHERE id = ?",
                Boolean.class,
                replacement))
        .isFalse();
  }

  @Test
  void 병합_이력은_병합_전과_병합_후의_역할_추가와_삭제를_반영한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long root = insertCustomer(office, manager, "대표");
    long middle = insertCustomer(office, manager, "중간");
    long leaf = insertCustomer(office, manager, "역할이 바뀌는 원본");
    var repository = new CustomerReadRepository(jdbcClient);
    var filter = new CustomerReadRepository.ListFilter("바뀌는 원본", "OTHER", false, null);
    String addRole =
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')";
    String removeRole = "DELETE FROM customer_demand_condition WHERE customer_id = ?";

    jdbcTemplate.update(addRole, leaf);
    mergeRow(root, middle, manager);
    mergeRow(middle, leaf, manager);
    assertThat(ids(repository.findKeywordPage(office, filter, 10, 0).rows())).isEmpty();

    jdbcTemplate.update(removeRole, leaf);
    assertThat(ids(repository.findKeywordPage(office, filter, 10, 0).rows())).containsExactly(root);

    jdbcTemplate.update(addRole, leaf);
    assertThat(ids(repository.findKeywordPage(office, filter, 10, 0).rows())).isEmpty();
    assertThat(repository.countList(office, filter)).isZero();

    var other = newStaff(OfficeMembershipRole.OWNER);
    jdbcTemplate.update(
        "UPDATE customer SET office_id = ?, managing_membership_id = ? WHERE id = ?",
        other.office().getId(),
        other.membership().getId(),
        leaf);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT merged_office_id FROM customer_merge_log WHERE merged_customer_id = ?",
                Long.class,
                leaf))
        .isEqualTo(other.office().getId());
    var rootName = new CustomerReadRepository.ListFilter("대표", "OTHER", false, null);
    assertThat(ids(repository.findKeywordPage(office, rootName, 10, 0).rows()))
        .containsExactly(root);
    assertThat(ids(repository.findKeywordPage(office, filter, 10, 0).rows())).isEmpty();
  }

  private record Fixture(
      long office, long otherOffice, long anomalyRoot, Map<String, Long> named) {}

  private record Need(
      String keyword, String role, boolean archived, String present, List<String> absent) {}

  private Fixture fixture() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long otherOffice = other.office().getId();
    long otherMember = other.membership().getId();
    long property = createProperty(cookieOf(owner), "역할 매물", categoryIdOf("APARTMENT"));
    Map<String, Long> named = new HashMap<>();
    for (int i = 0; i < 30; i++) {
      long id = insertCustomer(office, member, (i % 3 == 0 ? "기타 " : "대상 고객 ") + i);
      jdbcTemplate.update(
          "UPDATE customer SET phone = ?, updated_at = timestamptz '2026-01-01 00:00:00+00' +"
              + " make_interval(mins => ?) WHERE id = ?",
          "010-1000-" + String.format("%04d", i),
          (i * 7) % 30,
          id);
    }
    long root = insertCustomer(office, member, "남는 대표");
    named.put("chainRoot", root);
    long middle = insertCustomer(office, member, "대상 병합 중간");
    long deep = insertCustomer(office, member, "깊은 병합 원본");
    mergeRow(root, middle, member);
    mergeRow(middle, deep, member);
    long anomalyRoot = insertCustomer(office, member, "다른 사무소를 거친 대표");
    long foreign = insertCustomer(otherOffice, otherMember, "남의 사무소 병합");
    long below = insertCustomer(office, member, "아래 숨은 병합");
    mergeRow(anomalyRoot, foreign, member);
    mergeRow(foreign, below, otherMember);
    linkOwnerOccupant(office, property, below, "OWNER", "2024-01-01");
    long foreignRoot = insertCustomer(otherOffice, otherMember, "남의 대표");
    long reversed = insertCustomer(office, member, "거꾸로 병합");
    mergeRow(foreignRoot, reversed, otherMember);
    linkOwnerOccupant(office, property, reversed, "OCCUPANT", "2024-01-01");
    named.put("reversed", reversed);
    long cycleA = insertCustomer(office, member, "순환 갑");
    long cycleB = insertCustomer(office, member, "순환 을");
    mergeRow(cycleA, cycleB, member);
    mergeRow(cycleB, cycleA, member);
    named.put("cycleA", cycleA);
    named.put("cycleB", cycleB);
    long archivedRoot = insertCustomer(office, member, "보관된 대표");
    long archivedMember = insertCustomer(office, member, "보관 병합 원본");
    mergeRow(archivedRoot, archivedMember, member);
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archivedRoot);
    named.put("archivedRoot", archivedRoot);
    long demandRoot = insertCustomer(office, member, "수요 대표");
    long demandMember = insertCustomer(office, member, "대상 병합 수요");
    mergeRow(demandRoot, demandMember, member);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        demandMember);
    named.put("demandRoot", demandRoot);
    long ownerRoot = insertCustomer(office, member, "소유 대표");
    long ownerMember = insertCustomer(office, member, "대상 병합 소유");
    mergeRow(ownerRoot, ownerMember, member);
    linkOwnerOccupant(office, property, ownerMember, "OWNER", "2024-01-01");
    named.put("ownerRoot", ownerRoot);
    long directOwner = insertCustomer(office, member, "대상 직접 소유");
    linkOwnerOccupant(office, property, directOwner, "OWNER", "2024-01-01");
    named.put("directOwner", directOwner);
    long occupantRoot = insertCustomer(office, member, "점유 대표");
    long occupantMember = insertCustomer(office, member, "대상 병합 점유");
    mergeRow(occupantRoot, occupantMember, member);
    linkOwnerOccupant(office, property, occupantMember, "OCCUPANT", "2024-01-01");
    named.put("occupantRoot", occupantRoot);
    insertCustomer(otherOffice, otherMember, "대상 남의 고객");
    for (String name : List.of("아래", "거꾸로", "순환")) {
      long normalRoot = insertCustomer(office, member, "정상 대표");
      long normalMember = insertCustomer(office, member, name + " 정상 병합");
      mergeRow(normalRoot, normalMember, member);
      named.put(name + "Root", normalRoot);
      if (!name.equals("순환")) {
        linkOwnerOccupant(
            office, property, normalMember, name.equals("아래") ? "OWNER" : "OCCUPANT", "2024-01-01");
      }
    }
    long archivedDirect = insertCustomer(office, member, "대상 보관 고객");
    long archivedDeepRoot = insertCustomer(office, member, "보관 대표 둘");
    mergeRow(archivedDeepRoot, insertCustomer(office, member, "깊은 보관 원본"), member);
    jdbcTemplate.update(
        "UPDATE customer SET deleted_at = now() WHERE id IN (?, ?)",
        archivedDirect,
        archivedDeepRoot);
    named.put("archivedDirect", archivedDirect);
    named.put("archivedDeepRoot", archivedDeepRoot);
    jdbcTemplate.update(
        "UPDATE customer SET has_role_relation = EXISTS (SELECT 1 FROM customer_demand_condition"
            + " d WHERE d.customer_id = customer.id) OR EXISTS (SELECT 1 FROM"
            + " property_owner_occupant o WHERE o.customer_id = customer.id) WHERE office_id IN"
            + " (?, ?)",
        office,
        otherOffice);
    return new Fixture(office, otherOffice, anomalyRoot, named);
  }

  private List<Long> oracle(long office, String keyword, boolean archived, boolean scoped) {
    return oracle(office, keyword, null, archived, scoped);
  }

  private static String roleOf(String role, boolean scoped) {
    if (role == null) {
      return "";
    }
    String related =
        "(SELECT r.customer_id FROM (SELECT d.customer_id, 'DEMAND' AS kind FROM"
            + " customer_demand_condition d UNION ALL SELECT o.customer_id, o.role FROM"
            + " property_owner_occupant o WHERE o.office_id = :office) r"
            + (role.equals("OTHER") ? "" : " WHERE r.kind = '" + role + "'")
            + ")";
    String has =
        "(c.id IN "
            + related
            + " OR EXISTS (SELECT 1 FROM closure cl JOIN customer m ON m.id = cl.member_id WHERE"
            + " cl.root_id = c.id AND cl.member_id <> cl.root_id AND "
            + (scoped ? "m.office_id = :office AND " : "")
            + "cl.member_id IN "
            + related
            + "))";
    return role.equals("OTHER") ? " AND NOT " + has : " AND " + has;
  }

  private List<Long> oracle(
      long office, String keyword, String role, boolean archived, boolean scoped) {
    return oracle(office, keyword, role, archived, scoped, "c.updated_at DESC, c.id DESC");
  }

  private List<Long> oracle(
      long office, String keyword, String role, boolean archived, boolean scoped, String order) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", office);
    params.put("kw", "%" + keyword.toLowerCase() + "%");
    String digits = keyword.replaceAll("\\D", "");
    params.put("kwDigits", "%" + digits + "%");
    String sql =
        "WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id,"
            + " l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = :office AND"
            + " NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id ="
            + " l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM"
            + " closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN"
            + " customer member ON member.id = l.merged_customer_id"
            + (scoped ? " AND member.office_id = :office" : "")
            + ") SELECT c.id FROM customer c WHERE c.office_id = :office AND NOT EXISTS (SELECT 1"
            + " FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS"
            + (archived ? " NOT NULL" : " NULL")
            + " AND ("
            + keywordOf("c", digits)
            + " OR c.id IN (SELECT cl.root_id FROM closure cl JOIN customer m ON m.id ="
            + " cl.member_id WHERE "
            + (scoped ? "m.office_id = :office AND " : "")
            + "cl.member_id <> cl.root_id AND "
            + keywordOf("m", digits)
            + "))"
            + roleOf(role, scoped)
            + " ORDER BY "
            + order;
    return jdbcClient.sql(sql).params(params).query(Long.class).list();
  }

  private static String keywordOf(String alias, String digits) {
    String text =
        "lower(%s.name) LIKE :kw OR lower(coalesce(%s.phone, '')) LIKE :kw"
            + (!digits.isEmpty()
                ? " OR regexp_replace(coalesce(%s.phone, ''), '\\D', '', 'g') LIKE :kwDigits OR"
                    + " regexp_replace(coalesce(%s.secondary_phone, ''), '\\D', '', 'g') LIKE"
                    + " :kwDigits"
                : "");
    return "(" + text.replace("%s", alias) + ")";
  }

  private static List<Long> ids(List<CustomerReadRepository.ListRow> rows) {
    return rows.stream().map(CustomerReadRepository.ListRow::customerId).toList();
  }

  private static List<Long> window(List<Long> all, long offset, int limit) {
    int from = (int) Math.min(offset, all.size());
    return all.subList(from, Math.min(all.size(), from + limit));
  }

  @Test
  void 병합_고객에서_위로_찾는_키워드_조회는_변경_전_하향_닫힘과_같은_행과_건수를_낸다() throws Exception {
    var fixture = fixture();
    long office = fixture.office();
    var defaults = new CustomerReadRepository(jdbcClient);
    var dense = new CustomerReadRepository(jdbcClient, 0, 20_000, -1, 0);
    var large = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, -1, 0);
    var wideOther = new CustomerReadRepository(jdbcClient, 1_000_000, -1, -1, 0);
    var provenLargeOther = new CustomerReadRepository(jdbcClient, 1_000_000, 0, 0, 0);
    int nonEmpty = 0;
    for (String keyword : KEYWORDS) {
      for (boolean archived : List.of(false, true)) {
        for (String role : Arrays.asList(null, "DEMAND", "OWNER", "OCCUPANT", "OTHER")) {
          var filter = new CustomerReadRepository.ListFilter(keyword, role, archived, null);
          List<Long> scoped = oracle(office, keyword, role, archived, true);
          nonEmpty += scoped.isEmpty() ? 0 : 1;
          String label = keyword + "/" + role + "/" + archived;
          if ("OTHER".equals(role)) {
            assertThat(ids(provenLargeOther.findOtherRoleKeywordSlice(office, filter, 4, 0)))
                .as(label + " 사무소 규모 재조회 없는 조각")
                .isEqualTo(window(scoped, 0, 4));
            assertThat(provenLargeOther.countListBounded(office, filter, 1))
                .as(label + " 사무소 규모 재조회 없는 상한 건수")
                .isEqualTo(Math.min(scoped.size(), 2));
          }
          for (var repository : List.of(defaults, dense, large, wideOther)) {
            var page = repository.findKeywordPage(office, filter, 1_000, 0);
            assertThat(ids(page.rows())).as(label + " 전체 쪽").isEqualTo(scoped);
            assertThat(page.total()).as(label + " 정확 총건수").isEqualTo(scoped.size());
            assertThat(repository.countList(office, filter))
                .as(label + " 건수")
                .isEqualTo(scoped.size());
            assertThat(repository.countListBounded(office, filter, 1))
                .as(label + " 상한 건수")
                .isEqualTo(Math.min(scoped.size(), 2));
            for (long offset : List.of(0L, 2L, 5L)) {
              var part = repository.findKeywordPage(office, filter, 3, offset);
              assertThat(ids(part.rows()))
                  .as(label + " 쪽 " + offset)
                  .isEqualTo(window(scoped, offset, 3));
              assertThat(part.total()).as(label + " 쪽 총건수 " + offset).isEqualTo(scoped.size());
              List<Long> slice =
                  "OTHER".equals(role)
                      ? ids(repository.findOtherRoleKeywordSlice(office, filter, 4, offset))
                      : ids(repository.findKeywordSlice(office, filter, 4, offset));
              assertThat(slice).as(label + " 조각 " + offset).isEqualTo(window(scoped, offset, 4));
            }
            if (!archived && role == null) {
              assertThat(ids(repository.findListRows(office, filter, LocalDate.now(), 1_000, 0)))
                  .as(label + " 목록")
                  .isEqualTo(scoped);
            }
          }
          for (ListSort sort :
              List.of(
                  new ListSort("c.name", false),
                  new ListSort("c.name", true),
                  new ListSort("c.created_at", true),
                  new ListSort("c.created_at", false),
                  new ListSort("c.updated_at", false))) {
            var sorted = new CustomerReadRepository.ListFilter(keyword, role, archived, sort);
            List<Long> ordered =
                oracle(office, keyword, role, archived, true, sort.orderBy("c.id"));
            for (var repository : List.of(defaults, dense)) {
              String sortLabel = label + " 정렬 " + sort;
              assertThat(ids(repository.findKeywordPage(office, sorted, 1_000, 0).rows()))
                  .as(sortLabel)
                  .isEqualTo(ordered);
              for (long offset : List.of(0L, 2L, 5L)) {
                assertThat(ids(repository.findKeywordPage(office, sorted, 3, offset).rows()))
                    .as(sortLabel + " 쪽 " + offset)
                    .isEqualTo(window(ordered, offset, 3));
                List<Long> slice =
                    "OTHER".equals(role)
                        ? ids(repository.findOtherRoleKeywordSlice(office, sorted, 4, offset))
                        : ids(repository.findKeywordSlice(office, sorted, 4, offset));
                assertThat(slice)
                    .as(sortLabel + " 조각 " + offset)
                    .isEqualTo(window(ordered, offset, 4));
              }
            }
          }
        }
      }
    }
    assertThat(nonEmpty).isGreaterThan(20);
    var named = fixture.named();
    List<Need> needs =
        List.of(
            new Need("대상", null, false, "directOwner", List.of()),
            new Need("깊은", null, false, "chainRoot", List.of()),
            new Need("아래", null, false, "아래Root", List.of()),
            new Need("거꾸로", null, false, "거꾸로Root", List.of("reversed")),
            new Need("순환", null, false, "순환Root", List.of("cycleA", "cycleB")),
            new Need("대상", null, true, "archivedDirect", List.of()),
            new Need("보관", null, true, "archivedRoot", List.of()),
            new Need("깊은", null, true, "archivedDeepRoot", List.of()),
            new Need("병합", "DEMAND", false, "demandRoot", List.of("ownerRoot")),
            new Need("병합", "OWNER", false, "ownerRoot", List.of("demandRoot")),
            new Need("대상", "OWNER", false, "directOwner", List.of("occupantRoot")),
            new Need("아래", "OWNER", false, "아래Root", List.of()),
            new Need("병합", "OCCUPANT", false, "occupantRoot", List.of("ownerRoot")),
            new Need("거꾸로", "OCCUPANT", false, "거꾸로Root", List.of("reversed")),
            new Need(
                "병합",
                "OTHER",
                false,
                "chainRoot",
                List.of("demandRoot", "ownerRoot", "occupantRoot")),
            new Need("순환", "OTHER", false, "순환Root", List.of("cycleA", "cycleB")),
            new Need("보관", "OTHER", true, "archivedRoot", List.of()));
    for (Need need : needs) {
      var filter =
          new CustomerReadRepository.ListFilter(need.keyword(), need.role(), need.archived(), null);
      List<Long> rows = ids(defaults.findKeywordPage(office, filter, 1_000, 0).rows());
      String label = need.keyword() + "/" + need.role() + "/" + need.archived();
      assertThat(oracle(office, need.keyword(), need.role(), need.archived(), true))
          .as(label + " 기준")
          .contains(named.get(need.present()));
      assertThat(rows).as(label).contains(named.get(need.present()));
      for (String absent : need.absent()) {
        assertThat(rows).as(label + " 제외 " + absent).doesNotContain(named.get(absent));
      }
      assertThat(rows).as(label + " 이상 대표 제외").doesNotContain(fixture.anomalyRoot());
    }
    assertThat(oracle(office, "아래", "OWNER", false, false))
        .as("사무소 조건을 빼면 남의 사무소를 거친 병합의 소유 관계가 섞인다")
        .contains(fixture.anomalyRoot());
    assertThat(oracle(office, "아래", "OWNER", false, true)).doesNotContain(fixture.anomalyRoot());
    var belowOwner = new CustomerReadRepository.ListFilter("아래", "OWNER", false, null);
    assertThat(ids(defaults.findKeywordPage(office, belowOwner, 100, 0).rows()))
        .doesNotContain(fixture.anomalyRoot());
    assertThat(oracle(office, "아래", false, false))
        .as("사무소 조건을 빼면 남의 사무소를 거친 병합이 섞인다")
        .contains(fixture.anomalyRoot());
    assertThat(oracle(office, "아래", false, true)).doesNotContain(fixture.anomalyRoot());
    var below = new CustomerReadRepository.ListFilter("아래", null, false, null);
    assertThat(ids(defaults.findKeywordPage(office, below, 100, 0).rows()))
        .doesNotContain(fixture.anomalyRoot());
    var otherSide = new CustomerReadRepository.ListFilter("대상", null, false, null);
    List<Long> otherOfficeRows =
        ids(defaults.findKeywordPage(fixture.otherOffice(), otherSide, 100, 0).rows());
    List<Long> officeRows = ids(defaults.findKeywordPage(office, otherSide, 100, 0).rows());
    assertThat(otherOfficeRows).doesNotContainAnyElementsOf(officeRows);
    assertThat(otherOfficeRows).hasSize(1);
  }

  @Test
  void 기본_정렬_앞부분에서_고른_조각은_앞부분을_쓰지_않은_조각과_같다() throws Exception {
    var fixture = fixture();
    long office = fixture.office();
    Long visible =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM customer c WHERE c.office_id = ? AND c.deleted_at IS NULL AND"
                + " NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id ="
                + " c.id)",
            Long.class,
            office);
    assertThat(visible).isGreaterThan(30);
    List<CustomerReadRepository> withPrefix = new ArrayList<>();
    for (long budget : List.of(1L, 2L, 3L, visible - 1, visible, visible + 1, 2_000L)) {
      withPrefix.add(new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, 20_000, budget));
      withPrefix.add(new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, -1, budget));
    }
    var withoutPrefix = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, -1, 0);
    int used = 0;
    int fellBack = 0;
    for (String keyword : KEYWORDS) {
      var filter = new CustomerReadRepository.ListFilter(keyword, null, false, null);
      List<Long> expected = oracle(office, keyword, false, true);
      for (int limit : List.of(2, 3, 26)) {
        for (long offset : List.of(0L, 1L, 3L, 8L, 40L)) {
          List<Long> reference = ids(withoutPrefix.findKeywordSlice(office, filter, limit, offset));
          assertThat(reference).isEqualTo(window(expected, offset, limit));
          for (var repository : withPrefix) {
            String label = keyword + "/" + limit + "/" + offset;
            assertThat(ids(repository.findKeywordSlice(office, filter, limit, offset)))
                .as(label)
                .isEqualTo(reference);
            List<Long> prefix = repository.prefixSlice(office, filter, limit, offset);
            if (prefix == null) {
              fellBack++;
            } else {
              used++;
              assertThat(prefix).as(label + " 앞부분 결과").isEqualTo(reference);
            }
          }
        }
      }
    }
    assertThat(used).isGreaterThan(50);
    assertThat(fellBack).isGreaterThan(50);
    var full = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, -1, 2_000);
    var none = new CustomerReadRepository.ListFilter("없는검색어", null, false, null);
    assertThat(full.prefixSlice(office, none, 26, 0)).isEmpty();
    var tiny = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, -1, 1);
    assertThat(tiny.prefixSlice(office, none, 26, 0)).isNull();
    for (String keyword : KEYWORDS) {
      var other = new CustomerReadRepository.ListFilter(keyword, "OTHER", false, null);
      for (long offset : List.of(0L, 2L, 100L)) {
        List<Long> expected = window(oracle(office, keyword, "OTHER", false, true), offset, 3);
        assertThat(full.prefixSlice(office, other, 3, offset)).isEqualTo(expected);
        assertThat(ids(full.findOtherRoleKeywordSlice(office, other, 3, offset)))
            .isEqualTo(expected);
        assertThat(ids(tiny.findOtherRoleKeywordSlice(office, other, 3, offset)))
            .isEqualTo(expected);
      }
    }
    for (var filter :
        List.of(
            new CustomerReadRepository.ListFilter("대상", "OWNER", false, null),
            new CustomerReadRepository.ListFilter("대상", null, true, null),
            new CustomerReadRepository.ListFilter(
                "대상", null, false, new ListSort("c.name", true)))) {
      assertThat(full.prefixSlice(office, filter, 26, 0)).as(filter.toString()).isNull();
    }
    assertThat(full.prefixSlice(office, none, 26, 1_975)).isNull();
  }

  @Test
  void 기타_두_자리_검색은_역할과_병합을_거른_후_동일한_정렬과_커서를_적용한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long direct = insertCustomer(office, manager, "가상고객 12");
    long primary = insertCustomer(office, manager, "가상고객");
    long secondary = insertCustomer(office, manager, "가상고객");
    long root = insertCustomer(office, manager, "대표");
    long merged = insertCustomer(office, manager, "병합 원본");
    long withRole = insertCustomer(office, manager, "가상고객 12");
    long related = insertCustomer(office, manager, "수요 원본");
    long archived = insertCustomer(office, manager, "가상고객 12");
    long separate = insertCustomer(office, manager, "각각 한 자리");
    long foreign = insertCustomer(other.office().getId(), other.membership().getId(), "가상고객 12");
    mergeRow(root, merged, manager);
    mergeRow(withRole, related, manager);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition(customer_id, deal_type) VALUES (?, 'SALE')",
        related);
    jdbcTemplate.update(
        "UPDATE customer SET phone = NULL, secondary_phone = NULL, updated_at = now()"
            + " WHERE office_id = ?",
        office);
    jdbcTemplate.update("UPDATE customer SET phone = '1-2' WHERE id IN (?, ?)", primary, direct);
    jdbcTemplate.update(
        "UPDATE customer SET secondary_phone = '(1) 2' WHERE id IN (?, ?, ?)",
        merged,
        secondary,
        direct);
    jdbcTemplate.update(
        "UPDATE customer SET deleted_at = now() WHERE id IN (?, ?)", merged, archived);
    jdbcTemplate.update(
        "UPDATE customer SET phone = '1', secondary_phone = '2' WHERE id = ?", separate);

    for (var sort : Arrays.asList(null, new ListSort("c.name", false))) {
      var filter = new CustomerReadRepository.ListFilter("가상고객 12", "OTHER", false, sort);
      String order = sort == null ? "c.updated_at DESC, c.id DESC" : sort.orderBy("c.id");
      var expected = oracle(office, filter.keyword(), "OTHER", false, true, order);
      assertThat(expected).containsExactlyInAnyOrder(direct, primary, secondary, root);
      for (long threshold : List.of(20_000L, 0L)) {
        var repo = new CustomerReadRepository(jdbcClient, 50_000, threshold);
        var first = repo.findKeywordPageBounded(office, filter, 2, 0);
        assertThat(first.total()).isEqualTo(4);
        assertThat(ids(first.rows())).isEqualTo(window(expected, 0, 2));
        assertThat(ids(repo.findKeywordPageBounded(office, filter, 2, 2).rows()))
            .isEqualTo(window(expected, 2, 2));
        assertThat(repo.findKeywordPageBounded(office, filter, 2, 9).rows()).isEmpty();
        assertThat(repo.countListBounded(office, filter, 2)).isEqualTo(3);
        assertThat(ids(repo.findKeywordPageBounded(other.office().getId(), filter, 2, 0).rows()))
            .containsExactly(foreign);
        var anchor = first.rows().get(1);
        Object key = sort == null ? anchor.updatedAt() : anchor.name();
        var seek =
            Seek.of(
                sort, "c.updated_at", false, new Seek.Position(false, key, anchor.customerId()));
        assertThat(ids(repo.findSeekRows(office, filter, LocalDate.of(2026, 12, 27), 2, seek)))
            .isEqualTo(window(expected, 2, 2));
      }
    }
  }

  @Test
  void 두_자리_검색의_정확_페이지는_분기_상한_양쪽에서_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long root = insertCustomer(office, manager, "일치하지 않는 대표");
    long member = insertCustomer(office, manager, "병합 고객");
    long both = insertCustomer(office, manager, "가상고객 12 중복 대표");
    long secondMember = insertCustomer(office, manager, "두 번째 병합 고객");
    long direct = insertCustomer(office, manager, "가상고객 12 직접 일치");
    long near = insertCustomer(office, manager, "다른 고객");
    long foreign =
        insertCustomer(other.office().getId(), other.membership().getId(), "가상고객 12 타 사무소");
    jdbcTemplate.update(
        "UPDATE customer SET phone = NULL, secondary_phone = NULL WHERE id IN (?, ?, ?, ?, ?, ?,"
            + " ?)",
        root,
        member,
        both,
        secondMember,
        direct,
        near,
        foreign);
    jdbcTemplate.update(
        "UPDATE customer SET secondary_phone = '1-2' WHERE id IN (?, ?)", member, secondMember);
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", member);
    jdbcTemplate.update(
        "UPDATE customer SET phone = '1', secondary_phone = '2' WHERE id = ?", near);
    jdbcTemplate.update(
        "UPDATE customer SET phone = '(1) 2', secondary_phone = '1-2' WHERE id = ?", both);
    mergeRow(root, member, manager);
    mergeRow(both, secondMember, manager);

    var filter = new CustomerReadRepository.ListFilter("가상고객 12", null, false, null);
    List<Long> expected = oracle(office, filter.keyword(), false, true);
    assertThat(expected).containsExactlyInAnyOrder(root, both, direct);
    for (long threshold : List.of(1L, 100L)) {
      var repository = new CustomerReadRepository(jdbcClient, threshold, 20_000, -1, 2_000);
      assertThat(repository.countList(office, filter)).isEqualTo(expected.size());
      for (long offset : List.of(0L, 1L, 8L)) {
        var page = repository.findKeywordPage(office, filter, 2, offset);
        assertThat(page.total()).isEqualTo(expected.size());
        assertThat(ids(page.rows())).isEqualTo(window(expected, offset, 2));
      }
      assertThat(ids(repository.findKeywordPage(other.office().getId(), filter, 2, 0).rows()))
          .containsExactly(foreign);
      assertThat(repository.countList(other.office().getId(), filter)).isEqualTo(1);
    }

    var shortPrefix = new CustomerReadRepository(jdbcClient, 100, 20_000, -1, 2);
    for (long offset : List.of(0L, 1L, 2L, 3L)) {
      var page = shortPrefix.findKeywordPage(office, filter, 1, offset);
      assertThat(page.total()).isEqualTo(expected.size());
      assertThat(ids(page.rows())).isEqualTo(window(expected, offset, 1));
    }

    var repository = new CustomerReadRepository(jdbcClient);
    for (String role : List.of("OTHER", "DEMAND", "OWNER", "OCCUPANT")) {
      for (String keyword : List.of(filter.keyword(), "고객 1")) {
        var byRole = new CustomerReadRepository.ListFilter(keyword, role, false, null);
        var scoped = oracle(office, keyword, role, false, true);
        assertThat(repository.countList(office, byRole)).isEqualTo(scoped.size());
        assertThat(ids(repository.findKeywordSlice(office, byRole, 10, 0)))
            .containsExactlyElementsOf(window(scoped, 0, 10));
      }
    }

    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        secondMember);
    var otherPair = new CustomerReadRepository.ListFilter(filter.keyword(), "OTHER", false, null);
    var otherExpected = oracle(office, filter.keyword(), "OTHER", false, true);
    assertThat(otherExpected).containsExactlyInAnyOrder(root, direct);
    assertThat(repository.countList(office, otherPair)).isEqualTo(otherExpected.size());
    assertThat(repository.countList(other.office().getId(), otherPair)).isEqualTo(1);
    assertThat(repository.countListBounded(office, otherPair, 0)).isEqualTo(1);
    assertThat(repository.countListBounded(office, otherPair, 10)).isEqualTo(otherExpected.size());
    assertThat(repository.countListBounded(other.office().getId(), otherPair, 10)).isEqualTo(1);
    var largeOther = new CustomerReadRepository(jdbcClient, 100, 0, -1, 2_000);
    assertThat(largeOther.countList(office, otherPair)).isEqualTo(otherExpected.size());
    assertThat(largeOther.countList(other.office().getId(), otherPair)).isEqualTo(1);

    var zeroPair = new CustomerReadRepository.ListFilter("(0)8", null, false, null);
    jdbcTemplate.update("UPDATE customer SET secondary_phone = '08' WHERE id = ?", member);
    assertThat(repository.countList(office, filter)).isEqualTo(2);
    assertThat(repository.countList(office, zeroPair)).isEqualTo(1);
    assertThat(ids(repository.findKeywordPage(office, zeroPair, 10, 0).rows()))
        .containsExactly(root);

    jdbcTemplate.update(
        "UPDATE customer SET office_id = ?, managing_membership_id = ? WHERE id = ?",
        other.office().getId(),
        other.membership().getId(),
        member);
    assertThat(repository.countList(office, zeroPair)).isZero();
    assertThat(repository.countList(other.office().getId(), zeroPair)).isZero();
    jdbcTemplate.update("DELETE FROM customer_merge_log WHERE merged_customer_id = ?", member);
    jdbcTemplate.update("UPDATE customer SET deleted_at = NULL WHERE id = ?", member);
    assertThat(repository.countList(other.office().getId(), zeroPair)).isEqualTo(1);

    jdbcTemplate.update("DELETE FROM customer WHERE id = ?", member);
    assertThat(repository.countList(other.office().getId(), zeroPair)).isZero();

    long primaryPhoneOnly = insertCustomer(office, manager, "주번호 일치");
    long secondaryPhoneOnly = insertCustomer(office, manager, "보조번호 일치");
    jdbcTemplate.update(
        "UPDATE customer SET phone = '1-2', secondary_phone = NULL WHERE id = ?", primaryPhoneOnly);
    jdbcTemplate.update(
        "UPDATE customer SET phone = NULL, secondary_phone = '1-2' WHERE id = ?",
        secondaryPhoneOnly);
    assertThat(oracle(office, filter.keyword(), "OTHER", false, true))
        .containsExactlyInAnyOrder(direct, primaryPhoneOnly, secondaryPhoneOnly);
    assertThat(largeOther.countList(office, otherPair)).isEqualTo(3);
    assertThat(largeOther.countList(other.office().getId(), otherPair)).isEqualTo(1);
    assertThat(largeOther.countListBounded(office, otherPair, 1)).isEqualTo(2);
    assertThat(largeOther.countListBounded(office, otherPair, 10)).isEqualTo(3);
    assertThat(largeOther.countListBounded(other.office().getId(), otherPair, 10)).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer_exact_phone_pair WHERE customer_id = ?",
                Long.class,
                member))
        .isZero();
  }

  @Test
  void 앞부분에서_병합_멤버가_빠져도_뒤에_남은_일치_고객을_찾는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long root = insertCustomer(office, manager, "대표 고객");
    long merged = insertCustomer(office, manager, "병합 멤버");
    long expected = insertCustomer(office, manager, "목표 고객");
    mergeRow(root, merged, manager);
    jdbcTemplate.update(
        "UPDATE customer SET updated_at = now() + INTERVAL '1 day' WHERE id = ?", merged);

    var repository = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, -1, 1);
    for (String role : Arrays.asList(null, "OTHER")) {
      var filter = new CustomerReadRepository.ListFilter("목표", role, false, null);
      assertThat(repository.prefixSlice(office, filter, 1, 0)).isNull();
      List<Long> found =
          role == null
              ? ids(repository.findKeywordSlice(office, filter, 1, 0))
              : ids(repository.findOtherRoleKeywordSlice(office, filter, 1, 0));
      assertThat(found).containsExactly(expected);
    }
  }

  @Test
  void 앞부분_탐색이_실패해_일치_분기를_정렬해도_색인_걷기와_같은_행과_건수를_낸다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    List<Long> targets = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      long id = insertCustomer(office, manager, "후보 고객 " + i);
      targets.add(id);
      jdbcTemplate.update(
          "UPDATE customer SET updated_at = now() - make_interval(hours => ?) WHERE id = ?",
          500 + i,
          id);
    }
    long root = insertCustomer(office, manager, "대표 고객");
    long member = insertCustomer(office, manager, "후보 병합 멤버");
    mergeRow(root, member, manager);
    jdbcTemplate.update(
        "UPDATE customer SET updated_at = now() - make_interval(hours => 600) WHERE id IN (?, ?)",
        root,
        member);
    for (int i = 0; i < 30; i++) {
      long id = insertCustomer(office, manager, "기타 고객 " + i);
      jdbcTemplate.update(
          "UPDATE customer SET updated_at = now() - make_interval(hours => ?) WHERE id = ?", i, id);
    }
    jdbcTemplate.update(
        "UPDATE customer SET deleted_at = now() WHERE id = ?", targets.get(targets.size() - 1));

    var filter = new CustomerReadRepository.ListFilter("후보", null, false, null);
    List<Long> expected = oracle(office, filter.keyword(), false, true);
    assertThat(expected).hasSize(12);
    assertThat(expected).contains(root).doesNotContain(member);
    var otherOwner = newStaff(OfficeMembershipRole.OWNER);
    insertCustomer(otherOwner.office().getId(), otherOwner.membership().getId(), "후보 다른 사무소 고객");
    var sorted = new CustomerReadRepository(jdbcClient, 3, 20_000, -1, 20);
    var capped = new CustomerReadRepository(jdbcClient, 3, 20_000, -1, 20, 5);
    var walked = new CustomerReadRepository(jdbcClient, 3, 20_000, -1, 0);
    for (long offset : new long[] {0, 3, 8, 11}) {
      List<Long> window = window(expected, offset, 4);
      assertThat(ids(sorted.findKeywordSlice(office, filter, 4, offset))).isEqualTo(window);
      assertThat(ids(walked.findKeywordSlice(office, filter, 4, offset))).isEqualTo(window);
      assertThat(ids(capped.findKeywordSlice(office, filter, 4, offset))).isEqualTo(window);
      var bounded = sorted.findKeywordPageBounded(office, filter, 4, offset);
      assertThat(ids(bounded.rows())).isEqualTo(window);
      assertThat(bounded.total())
          .isEqualTo(walked.findKeywordPageBounded(office, filter, 4, offset).total());
    }
    assertThat(sorted.countListBounded(office, filter, 10_000)).isEqualTo(expected.size());
    assertThat(sorted.countListBounded(office, filter, 11)).isEqualTo(12);
    assertThat(sorted.countListBounded(office, filter, 12)).isEqualTo(12);
    assertThat(sorted.countListBounded(office, filter, 13)).isEqualTo(12);
  }

  @Test
  void 중개보조원은_고객_키워드_조각과_검색을_부를_수_없다() throws Exception {
    var deputy = newStaff(OfficeMembershipRole.DEPUTY);
    var cookie = cookieOf(deputy);
    for (String path : List.of("/api/customers/slice", "/api/customers/search")) {
      mockMvc
          .perform(
              jsonPostAs(
                  path, "{\"criteria\":{\"keyword\":\"대상\"},\"page\":0,\"size\":25}", cookie))
          .andExpect(status().isForbidden());
    }
  }
}
