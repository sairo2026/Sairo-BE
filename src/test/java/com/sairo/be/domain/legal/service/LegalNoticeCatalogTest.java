package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog.LegalNotice;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LegalNoticeCatalogTest {

  private static final Map<LegalNoticeRoute, String> GOLDEN_HASHES =
      Map.of(
          LegalNoticeRoute.SIGNUP,
              "070a3d6d220cf13629e2ecca439b38b3310488c5056f11b763bae51fdec2bb34",
          LegalNoticeRoute.OFFICE_REGISTER,
              "04995c3f3af827677b88a1bc2a142eb193393f272b99c66eaae0c77cfd1e45ff",
          LegalNoticeRoute.STAFF_REQUEST,
              "9954b40a8cbadd0dcf0f9a099d25eb87a1e7aba081372a9fef86ef377cb39db7",
          LegalNoticeRoute.INVITE_ACCEPT,
              "9954b40a8cbadd0dcf0f9a099d25eb87a1e7aba081372a9fef86ef377cb39db7",
          LegalNoticeRoute.STAFF_APPROVE,
              "6ad52511d19086edba6593788b9c7050052d9d02e4ce10c6cb2339351713fbe4",
          LegalNoticeRoute.EXISTING_USER_NOTICE,
              "7016cb9c66a3c4f24daec4fa2d3ad2c01e49d4b745e1038e59c25263205d98e6");

  @Test
  void 문구_버전은_모든_경로에서_정해진_문자열이다() {
    assertThat(LegalNoticeCatalog.VERSION).isEqualTo("2026-12-24.v1");
    assertThat(LegalNoticeCatalog.all())
        .extracting(LegalNotice::version)
        .containsOnly("2026-12-24.v1");
  }

  @Test
  void 경로와_항목_코드는_정책_표와_같고_고객_안내는_확인_대상이_아니다() {
    assertThat(LegalNoticeCatalog.all())
        .extracting(notice -> notice.route().name() + "/" + notice.itemCode())
        .containsExactly(
            "SIGNUP/LN_SIGNUP_ROLE_SCOPE",
            "OFFICE_REGISTER/LN_OFFICE_OWNER_DUTY",
            "STAFF_REQUEST/LN_STAFF_ACCOUNT_SCOPE",
            "INVITE_ACCEPT/LN_STAFF_ACCOUNT_SCOPE",
            "STAFF_APPROVE/LN_APPROVE_RESPONSIBILITY",
            "EXISTING_USER_NOTICE/LN_ROLE_CHANGE_NOTICE");
    assertThat(LegalNoticeRoute.fromCode("CUSTOMER_NOTICE")).isEmpty();
  }

  @Test
  void 내용_해시는_제목_본문_확인_문구를_구분자로_이은_UTF8_바이트의_SHA256이다() throws Exception {
    for (LegalNotice notice : LegalNoticeCatalog.all()) {
      byte[] joined =
          (notice.title() + "\u001F" + notice.body() + "\u001F" + notice.confirmText())
              .getBytes(StandardCharsets.UTF_8);
      String expected =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(joined));
      assertThat(notice.contentHash()).isEqualTo(expected).matches("[0-9a-f]{64}");
    }
  }

  @Test
  void 문구가_바뀌면_해시가_달라지므로_고정값을_바꾸려면_버전을_올려야_한다() {
    for (LegalNotice notice : LegalNoticeCatalog.all()) {
      assertThat(notice.contentHash())
          .as(notice.route() + " 문구를 바꿨다면 버전을 올리고 이 고정값을 새로 정한다")
          .isEqualTo(GOLDEN_HASHES.get(notice.route()));
    }
  }

  @Test
  void 해시는_구분자를_포함해_필드_경계가_다르면_달라진다() {
    assertThat(LegalNoticeCatalog.hash("가", "나다", "라"))
        .isNotEqualTo(LegalNoticeCatalog.hash("가나", "다", "라"));
    assertThat(LegalNoticeCatalog.hash("가", "나", "다"))
        .isEqualTo(LegalNoticeCatalog.hash("가", "나", "다"));
  }

  @Test
  void 같은_문구를_쓰는_직원_계정_안내는_참여_요청과_초대_수락의_해시가_같다() {
    assertThat(LegalNoticeCatalog.of(LegalNoticeRoute.STAFF_REQUEST).contentHash())
        .isEqualTo(LegalNoticeCatalog.of(LegalNoticeRoute.INVITE_ACCEPT).contentHash());
    assertThat(LegalNoticeCatalog.of(LegalNoticeRoute.SIGNUP).contentHash())
        .isNotEqualTo(LegalNoticeCatalog.of(LegalNoticeRoute.STAFF_REQUEST).contentHash());
  }

  @Test
  void 경로마다_제목_본문_확인_문구가_비어_있지_않다() {
    List<LegalNotice> all = LegalNoticeCatalog.all();
    assertThat(all).hasSize(6);
    for (LegalNotice notice : all) {
      assertThat(notice.title()).isNotBlank();
      assertThat(notice.body()).isNotBlank().doesNotContain("\u001F");
      assertThat(notice.confirmText()).isNotBlank();
    }
  }

  @Test
  void 같은_버전을_한_번만_쌓는_경로는_가입_직원_승인_변경_고지뿐이다() {
    assertThat(
            java.util.Arrays.stream(LegalNoticeRoute.values())
                .filter(LegalNoticeRoute::idempotent)
                .toList())
        .containsExactlyInAnyOrder(
            LegalNoticeRoute.SIGNUP,
            LegalNoticeRoute.STAFF_APPROVE,
            LegalNoticeRoute.EXISTING_USER_NOTICE);
    assertThat(
            java.util.Arrays.stream(LegalNoticeRoute.values())
                .filter(LegalNoticeRoute::standalone)
                .toList())
        .containsExactly(LegalNoticeRoute.EXISTING_USER_NOTICE);
  }
}
