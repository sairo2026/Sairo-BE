package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class SliceCursorTest {

  private static final ListSort UPDATED = new ListSort("c.updated_at", true);
  private static final ListSort NAME = new ListSort("c.name", false);

  @Test
  void 시각_키는_마이크로초_정밀도를_잃지_않고_왕복한다() {
    Instant time = Instant.parse("2026-12-19T01:02:03.123456Z");
    String token = SliceCursor.encode(false, UPDATED, time, 77L);
    Seek.Position position = SliceCursor.decode(token, UPDATED);
    assertThat(position.value()).isEqualTo(time);
    assertThat(position.id()).isEqualTo(77L);
    assertThat(position.before()).isFalse();
    Instant early = Instant.parse("1969-12-31T23:59:59.999999Z");
    assertThat(SliceCursor.decode(SliceCursor.encode(true, UPDATED, early, 1L), UPDATED).value())
        .isEqualTo(early);
  }

  @Test
  void 이름_키는_한글과_공백과_특수문자를_그대로_왕복한다() {
    for (String name : new String[] {"가나다 라마", "a.b|c", "", "Ab Cd", " 앞공백", "😀 이모지"}) {
      String token = SliceCursor.encode(true, NAME, name, 5L);
      Seek.Position position = SliceCursor.decode(token, NAME);
      assertThat(position.value()).isEqualTo(name);
      assertThat(position.before()).isTrue();
    }
  }

  @Test
  void 이름이_가장_길어도_표지는_한도_이내이고_서버가_낸_표지를_다시_받아들인다() {
    for (String longest : new String[] {"가".repeat(100), "😀".repeat(100)}) {
      String token = SliceCursor.encode(false, NAME, longest, 9_223_372_036_854_775_807L);
      assertThat(token.length()).isLessThanOrEqualTo(SliceCursor.MAX_LENGTH);
      assertThat(SliceCursor.decode(token, NAME).value()).isEqualTo(longest);
    }
  }

  @Test
  void 형식이_틀리거나_정렬이_다르거나_너무_길면_400이다() {
    String good = SliceCursor.encode(false, UPDATED, Instant.parse("2026-01-01T00:00:00Z"), 3L);
    String[] bad = {
      "",
      "x",
      "1.A.updated_at.D.abc.3",
      "1.X.updated_at.D.1.3",
      "2.A.updated_at.D.1.3",
      "1.A.updated_at.D.1.-3",
      "1.A.updated_at.D.1.0",
      "1.A.name.A.!!!.3",
      good + ".extra",
      "1.A.updated_at.D." + "9".repeat(30) + ".3",
      "A".repeat(SliceCursor.MAX_LENGTH + 1),
      "1.A.updated_at.D." + Long.MAX_VALUE + ".3",
      "1.A.updated_at.D." + Long.MIN_VALUE + ".3",
      "1.A.updated_at.D.253402300800000000.3",
      "1.A.updated_at.D.-62135596800000001.3"
    };
    for (String token : bad) {
      assertThatThrownBy(() -> SliceCursor.decode(token, UPDATED))
          .as(token)
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> {
                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
                assertThat(e.getFieldErrors()).extracting("field").containsExactly("cursor");
              });
    }
    String nul =
        "1.A.name.A."
            + java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString("가\u0000나".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + ".3";
    assertThatThrownBy(() -> SliceCursor.decode(nul, NAME)).isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> SliceCursor.decode(good, NAME)).isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> SliceCursor.decode(good, new ListSort("c.updated_at", false)))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> SliceCursor.decode(null, UPDATED))
        .isInstanceOf(BusinessException.class);
  }
}
