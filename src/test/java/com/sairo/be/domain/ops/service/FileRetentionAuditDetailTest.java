package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FileRetentionAuditDetailTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "010-1234-\\n5678 확인|***5678 확인",
        "010\\t1234\u20285678 확인|***5678 확인",
        "010-12\u200B34-5678 확인|***5678 확인",
        "1\\n010-1234-5678 확인|1 ***5678 확인",
        "02-123-4567 통화|***4567 통화",
        "010(1234)5678 통화|***5678 통화",
        "02)123-4567 통화|***4567 통화",
        "(02) 123-4567 통화|***4567 통화",
        "(010-1234-5678) 통화|(***5678) 통화",
        "+82 (0)10-1234-5678 통화|***5678 통화",
        "010-1234-5678 3자 통화|***5678 3자 통화",
        "김민수_010-1234-5678.pdf 확인|[파일] 확인",
        "김민수 010-1234-5678.pdf 확인|[파일] 확인",
        "분쟁 조정 중 김민수.pdf 확인|분쟁 조정 중 [파일] 확인",
        "분쟁 조정 중 김민수 계약서.pdf 확인|분쟁 조정 중 [파일] 확인",
        "임대인 김민수.pdf 확인|임대인 [파일] 확인",
        "정산 확인 후 홍 길동.pdf 보관|정산 확인 후 [파일] 보관",
        "분쟁 홍길동 김민수.pdf 확인|분쟁 [파일] 확인",
        "분쟁 John Smith.pdf 확인|분쟁 [파일] 확인",
        "분쟁 “김민수 자필 메모.pdf” 확인|분쟁 “[파일]” 확인",
        "분쟁 a.pdf 정산 b.xlsx 확인|분쟁 [파일] 정산 [파일] 확인",
        "per\\0son@example.com 회신|p***@example.com 회신",
        "김민수(서명).pdf 확인|[파일] 확인",
        "김민수 (최종 본).PDF를 확인|[파일]를 확인",
        "분쟁, 김민수 계약서.xlsx 확인|분쟁, [파일] 확인",
        "사유: 김민수[1].hwp|사유: [파일]",
        "C:\\\\보관함\\\\김 민수\\\\원본 자료.xlsx 정리|[파일] 정리",
        "C:\\\\보관함\\\\김민수 정리|[파일] 정리",
        "\\\\\\\\서버\\\\공유\\\\김민수 정리|[파일] 정리",
        "/보관함/김민수/원본 정리|[파일] 정리",
        "s3://bucket/a/b 정리|[파일] 정리",
        "office-registration/7/abc 정리|[파일] 정리",
        "properties/x/abc 정리|[파일] 정리"
      })
  void 새_사유와_이전_사유에서_연락처와_파일_이름과_저장_경로를_같은_규칙으로_가린다(String reason, String expected) {
    String text = reason.translateEscapes();
    assertThat(FileRetentionAuditDetail.held(3, text, null)).isEqualTo("days=3; 사유=" + expected);
    assertThat(FileRetentionAuditDetail.released(text, null)).isEqualTo("사유=" + expected);
    assertThat(FileRetentionAuditDetail.released(null, text))
        .isEqualTo("사유=사유 없음; 이전 보류 사유=" + expected);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "분쟁/정산/확인",
        "분쟁 / 정산 / 확인",
        "임대인/임차인/중개사 3자 확인",
        "2026/12/29 확인",
        "2026-12-29 10:30 회신 예정",
        "A/B/C 항목 확인",
        "계약금 1,000,000원 정산(2차) 확인",
        "정산 확인. 다음 주 재검토",
        "pdf 파일은 다음 주 확인",
        "2026.03.15 회신, 2026.04.15 재검토"
      })
  void 정상_사유는_그대로_남긴다(String reason) {
    assertThat(FileRetentionAuditDetail.released(reason, reason))
        .isEqualTo("사유=" + reason + "; 이전 보류 사유=" + reason);
  }
}
