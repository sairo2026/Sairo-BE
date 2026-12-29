package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.property.service.PropertyPhotoThumbnailService.Thumbnail;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PhotoThumbnailCacheTest {

  private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");

  private final Clock clock = mock(Clock.class);
  private final PhotoThumbnailCache cache = new PhotoThumbnailCache(clock);

  @BeforeEach
  void setUp() {
    when(clock.instant()).thenReturn(NOW);
  }

  private static Thumbnail bytes(int length) {
    return new Thumbnail(new byte[length], "image/jpeg");
  }

  @Test
  void 정한_시간이_지나면_버린다() {
    cache.put(1, bytes(10));
    when(clock.instant()).thenReturn(NOW.plus(PhotoThumbnailCache.TTL).minusMillis(1));
    assertThat(cache.get(1)).isPresent();
    when(clock.instant()).thenReturn(NOW.plus(PhotoThumbnailCache.TTL));
    assertThat(cache.get(1)).isEmpty();
    assertThat(cache.totalBytes()).isZero();
  }

  @Test
  void 전체_크기를_넘으면_오래_쓰지_않은_것부터_버리고_너무_큰_것은_담지_않는다() {
    int fits = PhotoThumbnailCache.MAX_TOTAL_BYTES / PhotoThumbnailCache.MAX_ENTRY_BYTES;
    for (int id = 0; id < fits; id++) {
      cache.put(id, bytes(PhotoThumbnailCache.MAX_ENTRY_BYTES));
    }
    assertThat(cache.get(0)).isPresent();
    cache.put(fits, bytes(1));
    assertThat(cache.get(0)).isPresent();
    assertThat(cache.get(1)).isEmpty();
    assertThat(cache.get(fits)).isPresent();
    assertThat(cache.totalBytes()).isLessThanOrEqualTo(PhotoThumbnailCache.MAX_TOTAL_BYTES);
    cache.put(fits + 1, bytes(PhotoThumbnailCache.MAX_ENTRY_BYTES + 1));
    assertThat(cache.get(fits + 1)).isEmpty();
  }

  @Test
  void 만들_수_없다는_표시도_개수를_제한해_담는다() {
    for (int id = 0; id <= PhotoThumbnailCache.MAX_ENTRIES; id++) {
      cache.put(id, Thumbnail.UNAVAILABLE);
    }
    assertThat(cache.get(0)).isEmpty();
    assertThat(cache.get(PhotoThumbnailCache.MAX_ENTRIES)).containsSame(Thumbnail.UNAVAILABLE);
  }
}
