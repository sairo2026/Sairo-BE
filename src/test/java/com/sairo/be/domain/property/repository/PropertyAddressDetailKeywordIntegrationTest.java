package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.TableReads;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class PropertyAddressDetailKeywordIntegrationTest extends PropertyIntegrationTestBase {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Autowired private JdbcClient jdbcClient;
  @Autowired private PlatformTransactionManager transactions;

  private TestData.Staff owner;
  private TestData.Staff other;
  private long office;
  private long category;
  private long spaced;
  private long unspaced;
  private long otherBuilding;
  private long lowFloor;
  private long archived;
  private long otherOfficeUnit;

  @BeforeEach
  void setUp() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    other = newStaff(OfficeMembershipRole.OWNER);
    office = owner.office().getId();
    category = categoryIdOf("APARTMENT");
    spaced = insert(owner, "래미안 퍼스티지", "서울 서초구 반포대로 1", "101동 1203호");
    unspaced = insert(owner, "래미안 원베일리", "서울 서초구 반포대로 2", "101동1204호");
    otherBuilding = insert(owner, "아크로리버", "서울 서초구 신반포로 3", "102동 1203호");
    lowFloor = insert(owner, "푸르지오", "서울 강남구 테헤란로 4", "3층 301호");
    insert(owner, "상세 없는 매물", "서울 강남구 테헤란로 5", null);
    archived = insert(owner, "보관 매물", "서울 강남구 테헤란로 6", "101동 1203호");
    jdbcTemplate.update("UPDATE property SET deleted_at = now() WHERE id = ?", archived);
    otherOfficeUnit = insert(other, "타 사무소 매물", "서울 서초구 반포대로 7", "101동 1203호");
  }

  private long insert(TestData.Staff staff, String name, String address, String detail) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO property (office_id, category_id, name, address, address_detail,"
                + " occupancy_status, managing_membership_id, registration_stage) VALUES (?, ?, ?,"
                + " ?, ?, 'VACANT', ?, 'ACTIVE') RETURNING id",
            Long.class,
            staff.office().getId(),
            category,
            name,
            address,
            detail,
            staff.membership().getId());
    return id == null ? -1 : id;
  }

  private static String criteria(String keyword) {
    var request = JSON.createObjectNode();
    request.putObject("criteria").put("keyword", keyword);
    return request.toString();
  }

  private PropertyReadRepository.ListFilter filter(String keyword, boolean archivedOnly) {
    return new PropertyReadRepository.ListFilter(
        keyword, null, null, null, null, null, null, null, null, null, archivedOnly, null, null);
  }

  private void assertEveryPath(String keyword, long... expected) {
    List<Long> ids = java.util.Arrays.stream(expected).boxed().toList();
    for (var repository :
        List.of(
            new PropertyReadRepository(jdbcClient), new PropertyReadRepository(jdbcClient, 0))) {
      var filter = filter(keyword, false);
      var page = repository.findKeywordPage(office, filter, 25, 0);
      assertThat(page.rows().stream().map(PropertyReadRepository.ListRow::propertyId))
          .as("page %s", keyword)
          .containsExactlyInAnyOrderElementsOf(ids);
      assertThat(page.total()).as("page total %s", keyword).isEqualTo(ids.size());
      assertThat(
              repository.findKeywordPageBounded(office, filter, 25, 0).rows().stream()
                  .map(PropertyReadRepository.ListRow::propertyId))
          .as("bounded %s", keyword)
          .containsExactlyInAnyOrderElementsOf(ids);
      assertThat(
              repository.findKeywordSlice(office, filter, 25, 0).stream()
                  .map(PropertyReadRepository.ListRow::propertyId))
          .as("slice %s", keyword)
          .containsExactlyInAnyOrderElementsOf(ids);
      assertThat(repository.countList(office, filter))
          .as("count %s", keyword)
          .isEqualTo(ids.size());
      assertThat(repository.countListBounded(office, filter, 10_000))
          .as("bounded count %s", keyword)
          .isEqualTo(ids.size());
    }
  }

  @Test
  void 동_호_키워드는_상세_주소에서_공백_차이와_상관없이_찾는다() {
    assertEveryPath("101동 1203호", spaced);
    assertEveryPath("101동1203호", spaced);
    assertEveryPath("101 동 1203 호", spaced);
    assertEveryPath("101동 1204호", unspaced);
    assertEveryPath("101동", spaced, unspaced);
    assertEveryPath("1203호", spaced, otherBuilding);
    assertEveryPath("301호", lowFloor);
  }

  @Test
  void 키워드에_동_호_조각이_없거나_세_글자_미만이면_상세_주소를_보지_않는다() {
    assertEveryPath("래미안", spaced, unspaced);
    assertEveryPath("반포대로", spaced, unspaced);
    assertEveryPath("3층");
    assertEveryPath("1203");
  }

  @Test
  void 건물명으로도_모든_목록_경로에서_같은_건수로_찾는다() {
    jdbcTemplate.update(
        "UPDATE property SET building_name = '가상 Tower' WHERE id IN (?, ?, ?, ?)",
        spaced,
        lowFloor,
        archived,
        otherOfficeUnit);
    jdbcTemplate.update("UPDATE property SET building_name = '래미안' WHERE id = ?", unspaced);
    assertEveryPath("가상 tower", spaced, lowFloor);
    assertEveryPath("TOWER", spaced, lowFloor);
    assertEveryPath("래미안", spaced, unspaced);
    assertEveryPath("tow_r");
    jdbcTemplate.update(
        "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
            + " managing_membership_id, registration_stage) SELECT ?, ?, '채움 ' || n, '서울시',"
            + " 'VACANT', ?, 'ACTIVE' FROM generate_series(1, 300) n",
        office,
        category,
        owner.membership().getId());
    assertEveryPath("가상 tower", spaced, lowFloor);
    assertThat(new PropertyReadRepository(jdbcClient).countList(office, filter("tower", true)))
        .isEqualTo(1);
  }

  @Test
  void 건물명_검색은_건물명이_채워져도_색인으로_찾은_매물만_읽는다() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("SET LOCAL statement_timeout = 0");
              jdbcTemplate.update(
                  "INSERT INTO property (office_id, category_id, name, address, address_detail,"
                      + " occupancy_status, managing_membership_id, registration_stage)"
                      + " SELECT ?, ?, '매물 ' || n, '서울시 ' || n, n || '호', 'VACANT', ?, 'ACTIVE'"
                      + " FROM generate_series(1, 40000) n",
                  office,
                  category,
                  owner.membership().getId());
              settle();
              var before = searches("매물 1234", 11);
              jdbcTemplate.update(
                  "UPDATE property SET building_name = '건물 ' || id WHERE office_id = ?", office);
              jdbcTemplate.update(
                  "UPDATE property SET building_name = '가상타워' WHERE id = ?", lowFloor);
              settle();
              var after = searches("매물 1234", 11);
              for (int i = 0; i < before.size(); i++) {
                assertThat(after.get(i)).as("%s: %s", i, before).isLessThan(before.get(i) + 100);
              }
              assertThat(searches("가상타워", 1)).allMatch(rows -> rows < 1_000);
            });
  }

  private void settle() {
    jdbcTemplate.queryForList(
        "SELECT gin_clean_pending_list(i.indexrelid) FROM pg_index i"
            + " JOIN pg_class c ON c.oid = i.indexrelid JOIN pg_am a ON a.oid = c.relam"
            + " WHERE i.indrelid = 'public.property'::regclass AND a.amname = 'gin'",
        Long.class);
    jdbcTemplate.execute("ANALYZE property");
  }

  private JdbcTemplate explaining(List<String> plans) {
    var planned =
        new JdbcTemplate(jdbcTemplate.getDataSource()) {
          @Override
          protected void handleWarnings(Statement statement) throws SQLException {
            for (var notice = statement.getWarnings();
                notice != null;
                notice = notice.getNextWarning()) {
              plans.add(notice.getMessage());
            }
          }
        };
    jdbcTemplate.execute("LOAD 'auto_explain'");
    jdbcTemplate.execute("SET LOCAL auto_explain.log_min_duration = 0");
    jdbcTemplate.execute("SET LOCAL auto_explain.log_level = 'notice'");
    jdbcTemplate.execute("SET LOCAL plan_cache_mode = 'force_custom_plan'");
    return planned;
  }

  private List<Long> searches(String keyword, int expected) {
    List<String> plans = new ArrayList<>();
    var planned = explaining(plans);
    var client = JdbcClient.create(planned);
    var repository = new PropertyReadRepository(client);
    var fields = new FieldSearchRepository(client);
    var plain = filter(keyword, false);
    var narrowed =
        new PropertyReadRepository.ListFilter(
            keyword, category, null, null, null, null, null, null, null, null, false, null, null);
    List<Supplier<Integer>> searches =
        List.of(
            () -> repository.findKeywordSlice(office, plain, 26, 0).size(),
            () -> repository.findKeywordSlice(office, narrowed, 26, 0).size(),
            () -> (int) repository.countListBounded(office, plain, 10_000),
            () -> fields.findByWordsAndUnit(office, List.of(keyword), null, null, 26).size());
    return searches.stream()
        .map(
            search ->
                rowsRead(
                    planned,
                    plans,
                    search,
                    expected,
                    "ix_property_name_trgm",
                    "ix_property_building_name_trgm"))
        .toList();
  }

  private long rowsRead(
      JdbcTemplate planned,
      List<String> plans,
      Supplier<Integer> search,
      int expected,
      String... indexes) {
    plans.clear();
    var reads =
        TableReads.of(
            jdbcTemplate,
            () -> {
              assertThat(search.get()).isEqualTo(expected);
              planned.queryForObject("SELECT 1", Integer.class);
            });
    String plan =
        plans.stream()
            .filter(text -> !text.contains("pg_stat_xact_user_tables"))
            .flatMap(String::lines)
            .filter(line -> line.contains("(cost="))
            .map(line -> line.strip().replaceAll(" width=[0-9]+", ""))
            .collect(Collectors.joining(" | "));
    assertThat(reads.scans().get("property")).as(plan).isZero();
    assertThat(plan).contains(indexes);
    return reads.rows().get("property");
  }

  @Test
  void 건물명과_동_호를_함께_찾아도_색인으로_찾은_매물만_읽는다() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("SET LOCAL statement_timeout = 0");
              jdbcTemplate.update(
                  "INSERT INTO property (office_id, category_id, name, address, address_detail,"
                      + " building_name, occupancy_status, managing_membership_id,"
                      + " registration_stage) SELECT ?, ?, '매물 ' || n, '서울시 ' || n, n || '호',"
                      + " '건물 ' || n, 'VACANT', ?, 'ACTIVE' FROM generate_series(1, 40000) n",
                  office,
                  category,
                  owner.membership().getId());
              jdbcTemplate.update(
                  "UPDATE property SET building_name = '가상타워', address_detail = '101동 1203호'"
                      + " WHERE id = ?",
                  lowFloor);
              settle();
              List<String> plans = new ArrayList<>();
              var planned = explaining(plans);
              var fields = new FieldSearchRepository(JdbcClient.create(planned));
              record Case(List<String> words, String dong, String ho, int expected) {}
              for (var search :
                  List.of(
                      new Case(List.of("가상타워"), "101", "1203", 1),
                      new Case(List.of("매물"), null, "1234", 1),
                      new Case(List.of(), "101", "1203", 2))) {
                assertThat(
                        rowsRead(
                            planned,
                            plans,
                            () ->
                                fields
                                    .findByWordsAndUnit(
                                        office, search.words(), search.dong(), search.ho(), 11)
                                    .size(),
                            search.expected(),
                            "trgm"))
                    .as("%s", search)
                    .isLessThan(1_000);
              }
            });
  }

  @Test
  void 와일드카드_문자는_글자로_비교하고_보관_매물과_다른_사무소는_제외한다() {
    assertEveryPath("1_1동");
    assertEveryPath("100%동");
    var repository = new PropertyReadRepository(jdbcClient);
    var archivedFilter = filter("101동 1203호", true);
    assertThat(
            repository.findKeywordPage(office, archivedFilter, 25, 0).rows().stream()
                .map(PropertyReadRepository.ListRow::propertyId))
        .containsExactly(archived);
    assertThat(repository.countList(office, archivedFilter)).isEqualTo(1);
    assertThat(
            repository
                .findKeywordPage(other.office().getId(), filter("101동 1203호", false), 25, 0)
                .rows()
                .stream()
                .map(PropertyReadRepository.ListRow::propertyId))
        .containsExactly(otherOfficeUnit);
  }

  @Test
  void 앞부분_예산을_벗어난_오래된_매물도_동_호로_찾고_건수가_같다() {
    jdbcTemplate.update(
        "INSERT INTO property (office_id, category_id, name, address, address_detail,"
            + " occupancy_status, managing_membership_id, registration_stage) SELECT ?, ?, '채움 '"
            + " || n, '서울시', '99동 ' || n || '호', 'VACANT', ?, 'ACTIVE' FROM generate_series(1,"
            + " 300) n",
        office,
        category,
        owner.membership().getId());
    assertEveryPath("101동 1203호", spaced);
    assertEveryPath("101동", spaced, unspaced);
    var repository = new PropertyReadRepository(jdbcClient);
    assertThat(repository.countList(office, filter("99동", false))).isEqualTo(300);
    assertThat(repository.findKeywordSlice(office, filter("99동", false), 25, 0)).hasSize(25);
    assertThat(repository.findKeywordPage(office, filter("99동", false), 25, 275).rows())
        .hasSize(25);
  }

  @Test
  void 목록_API는_상세_주소로_찾고_다른_사무소_매물은_보이지_않는다() throws Exception {
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(authedGet("/api/properties", cookie).param("keyword", "101동 1203호"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].propertyId").value(spaced))
        .andExpect(jsonPath("$.items[0].addressDetail").value("101동 1203호"));
    mockMvc
        .perform(authedGet("/api/properties", cookie).param("keyword", "101동"))
        .andExpect(jsonPath("$.totalElements").value(2));
    var slice =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/properties/slice", criteria("101동 1203호"), cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(slice.get("items").size()).isEqualTo(1);
    assertThat(slice.get("items").get(0).get("propertyId").longValue()).isEqualTo(spaced);
    mockMvc
        .perform(jsonPostAs("/api/properties/count", criteria("101동"), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.capped").value(false));
    mockMvc
        .perform(authedGet("/api/properties", cookieOf(other)).param("keyword", "101동 1203호"))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].propertyId").value(otherOfficeUnit));
  }

  @Test
  void 상세_주소_안의_키워드가_매물명이나_주소_일치와_겹쳐도_한_번만_센다() {
    jdbcTemplate.update("UPDATE property SET name = '101동 래미안' WHERE id = ?", spaced);
    assertEveryPath("101동", spaced, unspaced);
  }
}
