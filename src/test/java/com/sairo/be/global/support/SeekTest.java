package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SeekTest {

  private static final Seek.Position AFTER = new Seek.Position(false, Instant.EPOCH, 5L);
  private static final Seek.Position BEFORE = new Seek.Position(true, Instant.EPOCH, 5L);

  @Test
  void 내림차순_정렬에서_뒤쪽은_작은_값과_같은_값의_작은_id이다() {
    Seek seek = Seek.of(null, "c.updated_at", false, AFTER);
    assertThat(seek.predicate("c.id"))
        .isEqualTo(
            " AND c.updated_at <= :seekValue AND (c.updated_at < :seekValue OR c.id < :seekId)");
    assertThat(seek.orderBy("c.id")).isEqualTo("c.updated_at DESC, c.id DESC");
  }

  @Test
  void 내림차순_정렬에서_앞쪽은_큰_값과_같은_값의_큰_id를_뒤집은_순서로_읽는다() {
    Seek seek = Seek.of(null, "c.updated_at", true, BEFORE);
    assertThat(seek.predicate("c.id"))
        .isEqualTo(
            " AND c.updated_at >= :seekValue AND (c.updated_at > :seekValue OR c.id > :seekId)");
    assertThat(seek.orderBy("c.id")).isEqualTo("c.updated_at ASC, c.id ASC");
  }

  @Test
  void 오름차순_정렬은_부등호가_반대이고_id는_계속_내림차순_기준이다() {
    var name = new ListSort("c.name", false);
    assertThat(Seek.of(name, "c.updated_at", false, AFTER).predicate("c.id"))
        .isEqualTo(" AND c.name >= :seekValue AND (c.name > :seekValue OR c.id < :seekId)");
    assertThat(Seek.of(name, "c.updated_at", false, AFTER).orderBy("c.id"))
        .isEqualTo("c.name ASC, c.id DESC");
    assertThat(Seek.of(name, "c.updated_at", true, BEFORE).predicate("c.id"))
        .isEqualTo(" AND c.name <= :seekValue AND (c.name < :seekValue OR c.id > :seekId)");
    assertThat(Seek.of(name, "c.updated_at", true, BEFORE).orderBy("c.id"))
        .isEqualTo("c.name DESC, c.id ASC");
  }

  @Test
  void 끝에서_읽기는_조건_없이_정렬만_뒤집는다() {
    Seek last = Seek.of(null, "p.updated_at", true, null);
    assertThat(last.predicate("p.id")).isEmpty();
    assertThat(last.orderBy("p.id")).isEqualTo("p.updated_at ASC, p.id ASC");
    Map<String, Object> params = new HashMap<>();
    last.bind(params);
    assertThat(params).isEmpty();
  }

  @Test
  void 값은_바인드_파라미터로만_전달하고_시각은_오프셋_시각으로_바꾼다() {
    Map<String, Object> params = new HashMap<>();
    Seek.of(null, "c.updated_at", false, AFTER).bind(params);
    assertThat(params.get(Seek.VALUE)).isInstanceOf(OffsetDateTime.class);
    assertThat(params.get(Seek.ID)).isEqualTo(5L);
    assertThat(Seek.of(null, "c.updated_at", false, AFTER).predicate("c.id"))
        .doesNotContainPattern("[0-9]");
  }
}
