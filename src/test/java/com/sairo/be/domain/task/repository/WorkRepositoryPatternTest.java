package com.sairo.be.domain.task.repository;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WorkRepositoryPatternTest {

  @Test
  void 이름_검색어의_LIKE_와일드카드와_이스케이프_문자는_글자_그대로_취급한다() {
    assertThat(WorkRepository.likePattern("김")).isEqualTo("%김%");
    assertThat(WorkRepository.likePattern("100%")).isEqualTo("%100\\%%");
    assertThat(WorkRepository.likePattern("a_b")).isEqualTo("%a\\_b%");
    assertThat(WorkRepository.likePattern("a\\b")).isEqualTo("%a\\\\b%");
  }
}
