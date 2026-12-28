package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LiveChargingGuardOpeningTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC);
  private static final String LIVE_KEY = "live_sk_example";

  private final LiveBillingOpenings openings = mock(LiveBillingOpenings.class);

  private static BillingProperties properties(boolean started) {
    return new BillingProperties(1000, Duration.ofMinutes(15), started, "", "", List.of());
  }

  private LiveChargingGuard guard(
      boolean started, String liveKey, boolean publicOpen, List<Long> environmentOffices) {
    return new LiveChargingGuard(
        properties(started), "", liveKey, CLOCK, publicOpen, environmentOffices, openings);
  }

  @Test
  void 환경이_닫혀_있어도_DB로_연_사무소만_허용한다() {
    when(openings.isOpen(7L)).thenReturn(true);
    LiveChargingGuard guard = guard(true, LIVE_KEY, false, List.of());

    assertThat(guard.officeAllowed(7L)).isTrue();
    assertThat(guard.officeAllowed(8L)).isFalse();
    assertThatThrownBy(() -> guard.requireOfficeAllowed(8L))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
    guard.requireOfficeAllowed(7L);
    guard.requireChargeAllowed(7L);
  }

  @Test
  void 환경_허용_목록에_있는_일반_사무소는_개방_이력을_조회하지_않는다() {
    LiveChargingGuard listed = guard(true, LIVE_KEY, false, List.of(4L));
    LiveChargingGuard everyone = guard(true, LIVE_KEY, true, List.of());

    assertThat(listed.officeAllowed(4L)).isTrue();
    assertThat(everyone.officeAllowed(9L)).isTrue();
    verify(openings, never()).isOpen(anyLong());
  }

  @Test
  void 라이브_키가_없으면_일반_사무소를_기존대로_허용한다() {
    LiveChargingGuard test = guard(false, "", false, List.of());

    assertThat(test.officeAllowed(9L)).isTrue();
    assertThat(test.officeAllowed(null)).isTrue();
    verify(openings, never()).isOpen(anyLong());
  }

  @Test
  void 신규_내부_시험은_공개_또는_일반_목록과_별개로_별도_승인과_개방을_요구한다() {
    long officeId = 5L;
    when(openings.isNewInternalTestOffice(officeId)).thenReturn(true);
    var guard = guard(true, LIVE_KEY, true, List.of(officeId));
    assertThat(guard.officeAllowed(officeId)).isFalse();
    assertThatThrownBy(() -> guard.requireEligibleInternalTestOpening(officeId))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.FEATURE_NOT_OPEN);

    when(openings.internalTestPaymentApproved(officeId)).thenReturn(true);
    guard.requireEligibleInternalTestOpening(officeId);
    assertThat(guard.officeAllowed(officeId)).isFalse();

    when(openings.internalTestManualPaymentOpen(officeId)).thenReturn(true);
    assertThat(guard.officeAllowed(officeId)).isTrue();
    guard.requireChargeAllowed(officeId);
    assertThat(guard.officeAllowedForScheduledRun(officeId)).isFalse();
    assertThat(guard.officeAllowedForScheduledFirstCharge(officeId)).isFalse();
  }

  @Test
  void 사무소_번호가_없으면_DB를_조회하지_않고_거절한다() {
    LiveChargingGuard guard = guard(true, LIVE_KEY, false, List.of(4L));

    assertThat(guard.officeAllowed(null)).isFalse();
    verify(openings, never()).isOpen(anyLong());
  }

  @Test
  void 환경_목록이_있어도_목록_밖_사무소를_DB로_열_수_있다() {
    when(openings.isOpen(5L)).thenReturn(true);
    LiveChargingGuard guard = guard(true, LIVE_KEY, false, List.of(4L));

    assertThat(guard.officeAllowed(4L)).isTrue();
    assertThat(guard.officeAllowed(5L)).isTrue();
    assertThat(guard.officeAllowed(6L)).isFalse();
  }

  @Test
  void 청구_시작_스위치가_꺼져_있으면_DB로_열어도_결제는_거절한다() {
    when(openings.isOpen(7L)).thenReturn(true);
    LiveChargingGuard guard = guard(false, LIVE_KEY, false, List.of());

    assertThat(guard.officeAllowed(7L)).isTrue();
    assertThatThrownBy(() -> guard.requireChargeAllowed(7L))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 열린_사무소가_없고_전체_개방도_아니면_자동_청구_배치는_닫혀_있다() {
    when(openings.anyOpen()).thenReturn(false);
    LiveChargingGuard guard = guard(true, LIVE_KEY, false, List.of(5L));

    assertThat(guard.canRunScheduledCharges()).isFalse();
    assertThat(guard.isBlockedForScheduledRun("billing-renewal")).isTrue();
    assertThat(guard.isBlockedForScheduledRun("billing-retry")).isTrue();
    assertThat(guard.officeAllowedForScheduledRun(5L)).isFalse();
    assertThat(guard(true, LIVE_KEY, true, List.of()).canRunScheduledCharges()).isTrue();
  }

  @Test
  void 열린_사무소가_있으면_전체_개방_전에도_그_사무소만_자동_청구_배치_대상이다() {
    when(openings.anyOpen()).thenReturn(true);
    when(openings.isOpen(7L)).thenReturn(true);
    LiveChargingGuard guard = guard(true, LIVE_KEY, false, List.of(5L));

    assertThat(guard.canRunScheduledCharges()).isTrue();
    assertThat(guard.isBlockedForScheduledRun("billing-renewal")).isFalse();
    assertThat(guard.officeAllowedForScheduledRun(7L)).isTrue();
    assertThat(guard.officeAllowedForScheduledRun(8L)).isFalse();
    assertThat(guard.officeAllowedForScheduledRun(5L)).isFalse();
    assertThat(guard.officeAllowedForScheduledRun(null)).isFalse();
    guard.requireScheduledOfficeAllowed(7L);
    assertThatThrownBy(() -> guard.requireScheduledOfficeAllowed(8L))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void 청구_시작_스위치가_꺼져_있으면_열린_사무소가_있어도_자동_청구_배치는_닫혀_있다() {
    when(openings.anyOpen()).thenReturn(true);

    assertThat(guard(false, LIVE_KEY, false, List.of()).canRunScheduledCharges()).isFalse();
  }

  @Test
  void 전체_개방이면_자동_청구_배치_대상은_기존처럼_환경_허용만_따른다() {
    when(openings.isOpen(7L)).thenReturn(true);
    LiveChargingGuard guard = guard(true, LIVE_KEY, true, List.of(5L));

    assertThat(guard.officeAllowedForScheduledRun(5L)).isTrue();
    assertThat(guard.officeAllowedForScheduledRun(7L)).isFalse();
    assertThat(guard.officeAllowedForScheduledRun(8L)).isFalse();
    assertThat(guard(true, LIVE_KEY, true, List.of()).officeAllowedForScheduledRun(8L)).isTrue();
  }

  @Test
  void 첫_자동_청구와_선결제_대기_종료는_개방_이력이_아니라_전체_개방과_환경만_따른다() {
    when(openings.isOpen(7L)).thenReturn(true);
    LiveChargingGuard restricted = guard(true, LIVE_KEY, false, List.of(5L));
    LiveChargingGuard everyone = guard(true, LIVE_KEY, true, List.of());
    LiveChargingGuard listedPublic = guard(true, LIVE_KEY, true, List.of(5L));

    assertThat(restricted.officeAllowedForScheduledFirstCharge(7L)).isFalse();
    assertThat(restricted.officeAllowedForScheduledFirstCharge(5L)).isFalse();
    assertThat(everyone.officeAllowedForScheduledFirstCharge(9L)).isTrue();
    assertThat(listedPublic.officeAllowedForScheduledFirstCharge(5L)).isTrue();
    assertThat(listedPublic.officeAllowedForScheduledFirstCharge(7L)).isFalse();
    assertThatThrownBy(() -> restricted.requireScheduledFirstChargeOfficeAllowed(7L))
        .isInstanceOf(BusinessException.class);
    assertThat(guard(true, "", false, List.of()).officeAllowedForScheduledFirstCharge(1L)).isTrue();
  }

  @Test
  void 청구_직전_재확인은_개방_이력_또는_전체_개방_환경만으로_갱신을_막는다() {
    when(openings.isOpen(7L)).thenReturn(true);
    LiveChargingGuard restricted = guard(true, LIVE_KEY, false, List.of(5L));

    restricted.requireScheduledChargeAllowed(7L, false);
    assertThatThrownBy(() -> restricted.requireScheduledChargeAllowed(5L, false))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> restricted.requireScheduledChargeAllowed(7L, true))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void 라이브_키가_없으면_자동_청구_배치_판정은_기존처럼_모두_허용한다() {
    LiveChargingGuard test = guard(true, "", false, List.of());

    assertThat(test.canRunScheduledCharges()).isTrue();
    assertThat(test.officeAllowedForScheduledRun(3L)).isTrue();
    verify(openings).isNewInternalTestOffice(3L);
    verifyNoMoreInteractions(openings);
  }

  @Test
  void 개방_정보가_없는_기존_생성자는_환경만_본다() {
    LiveChargingGuard legacy =
        new LiveChargingGuard(properties(true), "", LIVE_KEY, CLOCK, false, List.of(4L));

    assertThat(legacy.officeAllowed(4L)).isTrue();
    assertThat(legacy.officeAllowed(5L)).isFalse();
  }

  @Test
  void 열린_사무소가_없으면_모든_조합에서_기존_판정과_같고_열려_있으면_기존_또는_개방이다() {
    Set<Long> opened = Set.of(2L, 4L);
    when(openings.isOpen(anyLong())).thenAnswer(call -> opened.contains(call.<Long>getArgument(0)));
    LiveBillingOpenings none = mock(LiveBillingOpenings.class);
    List<List<Long>> lists = List.of(List.of(), List.of(1L), List.of(1L, 2L));
    for (String key : new String[] {"", LIVE_KEY}) {
      for (boolean publicOpen : new boolean[] {false, true}) {
        for (List<Long> environment : lists) {
          LiveChargingGuard legacy =
              new LiveChargingGuard(properties(true), "", key, CLOCK, publicOpen, environment);
          LiveChargingGuard withEmpty =
              new LiveChargingGuard(
                  properties(true), "", key, CLOCK, publicOpen, environment, none);
          LiveChargingGuard withOpened =
              new LiveChargingGuard(
                  properties(true), "", key, CLOCK, publicOpen, environment, openings);
          for (Long office : new Long[] {null, 1L, 2L, 3L, 4L}) {
            assertThat(withEmpty.officeAllowed(office))
                .as("%s %s %s %s", key, publicOpen, environment, office)
                .isEqualTo(legacy.officeAllowed(office));
            assertThat(withOpened.officeAllowed(office))
                .as("%s %s %s %s", key, publicOpen, environment, office)
                .isEqualTo(
                    legacy.officeAllowed(office) || (office != null && opened.contains(office)));
          }
        }
      }
    }
  }

  @Test
  void 환경_허용_여부는_개방_이력과_따로_알려_준다() {
    when(openings.isOpen(7L)).thenReturn(true);
    LiveChargingGuard guard = guard(true, LIVE_KEY, false, List.of(4L));

    assertThat(guard.allowedByEnvironment(4L)).isTrue();
    assertThat(guard.allowedByEnvironment(7L)).isFalse();
    verify(openings).isNewInternalTestOffice(4L);
    verify(openings).isNewInternalTestOffice(7L);
    verifyNoMoreInteractions(openings);
  }
}
