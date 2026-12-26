package com.sairo.be.domain.task.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.task.service.WorkInput.Ref;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class WorkInputTest {

  private static final JsonMapper MAPPER = new JsonMapper();

  @Test
  void 항목은_업무_고객_매물_순으로_정렬되어_기존_업무_수정과_행_락_순서가_같다() {
    List<Ref> refs =
        WorkInput.items(
            MAPPER.readTree(
                "{\"items\":[{\"targetType\":\"TASK\",\"targetId\":2,\"version\":1},"
                    + "{\"targetType\":\"CUSTOMER\",\"targetId\":9,\"version\":1},"
                    + "{\"targetType\":\"CUSTOMER\",\"targetId\":3,\"version\":1}]}"),
            true);

    assertThat(refs).extracting(Ref::type).containsExactly("TASK", "CUSTOMER", "CUSTOMER");
    assertThat(refs).extracting(Ref::id).containsExactly(2L, 3L, 9L);
  }

  @Test
  void 중복_항목과_빈_배열과_알_수_없는_종류는_거부한다() {
    assertThatThrownBy(
            () ->
                WorkInput.items(
                    MAPPER.readTree(
                        "{\"items\":[{\"targetType\":\"TASK\",\"targetId\":2,\"version\":1},"
                            + "{\"targetType\":\"TASK\",\"targetId\":2,\"version\":1}]}"),
                    true))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> WorkInput.items(MAPPER.readTree("{\"items\":[]}"), true))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> WorkInput.type("CONTRACT")).isInstanceOf(RuntimeException.class);
  }

  @Test
  void 항목은_최대_100건이다() {
    StringBuilder body = new StringBuilder("{\"items\":[");
    for (int i = 1; i <= 101; i++) {
      body.append(i > 1 ? "," : "")
          .append("{\"targetType\":\"TASK\",\"targetId\":")
          .append(i)
          .append(",\"version\":0}");
    }
    body.append("]}");
    assertThatThrownBy(() -> WorkInput.items(MAPPER.readTree(body.toString()), true))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void 구성원_배열은_정수만_받고_중복은_하나로_합친다() {
    assertThat(WorkInput.longs(MAPPER.readTree("{\"ids\":[3,3,4]}"), "ids", false))
        .containsExactly(3L, 4L);
    assertThatThrownBy(() -> WorkInput.longs(MAPPER.readTree("{\"ids\":[\"x\"]}"), "ids", false))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> WorkInput.longs(MAPPER.readTree("{\"ids\":[]}"), "ids", true))
        .isInstanceOf(RuntimeException.class);
  }
}
