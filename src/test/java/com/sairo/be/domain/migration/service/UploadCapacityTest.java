package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class UploadCapacityTest {

  @Test
  void 한_사무소가_자리를_모두_써도_다른_사무소는_바로_쓴다() {
    var capacity = new UploadCapacity(8, 3);
    for (int slot = 0; slot < 3; slot++) {
      assertThat(capacity.tryAcquire("office:1", 1)).isTrue();
    }

    assertThat(capacity.tryAcquire("office:1", 1)).isFalse();
    assertThat(capacity.tryAcquire("office:2", 1)).isTrue();

    capacity.release("office:1", 1);
    assertThat(capacity.tryAcquire("office:1", 1)).isTrue();
  }

  @Test
  void 전체_크기를_넘으면_막고_돌려주면_다시_받는다() {
    var capacity = new UploadCapacity(60, 1);
    assertThat(capacity.tryAcquire("office:1", 20)).isTrue();
    assertThat(capacity.tryAcquire("office:2", 20)).isTrue();
    assertThat(capacity.tryAcquire("user:3", 21)).isFalse();
    assertThat(capacity.tryAcquire("user:3", 20)).isTrue();
    assertThat(capacity.tryAcquire("office:4", 1)).isFalse();

    capacity.release("office:1", 20);
    assertThat(capacity.tryAcquire("office:4", 1)).isTrue();
  }

  @Test
  void 혼자_쓸_때는_한도보다_큰_요청도_받아_끝없이_기다리지_않게_한다() {
    var capacity = new UploadCapacity(10, 1);
    assertThat(capacity.tryAcquire("user:1", 50)).isTrue();
    assertThat(capacity.tryAcquire("user:2", 1)).isFalse();
    capacity.release("user:1", 50);
    assertThat(capacity.tryAcquire("user:2", 1)).isTrue();
  }
}
