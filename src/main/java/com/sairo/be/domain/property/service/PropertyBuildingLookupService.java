package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.BuildingLookup.Candidates;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Register;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Status;
import com.sairo.be.domain.property.dto.response.BuildingLookup.UnitAreas;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Units;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class PropertyBuildingLookupService {

  private static final Logger log = LoggerFactory.getLogger(PropertyBuildingLookupService.class);
  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
  private static final String KEY_PREFIX = "sairo:building-lookup:";
  private static final String ABSENT = "ABSENT";
  private static final Duration SEARCH_TTL = Duration.ofHours(6);
  private static final Duration REGISTER_TTL = Duration.ofHours(12);
  private static final Duration ABSENT_TTL = Duration.ofMinutes(30);
  private static final Duration NO_MATCH_TTL = Duration.ofMinutes(5);
  private static final long DAILY_COUNTER_SECONDS = Duration.ofDays(2).toSeconds();
  private static final int MAX_CONCURRENT_CALLS = 6;
  private static final RateLimitRule MEMBER_RATE =
      RateLimitRule.of("BUILDING_LOOKUP_MEMBER", 30, Duration.ofMinutes(1));
  private static final RateLimitRule OFFICE_RATE =
      RateLimitRule.of("BUILDING_LOOKUP_OFFICE", 120, Duration.ofMinutes(1));
  private static final Pattern VALID_QUERY = Pattern.compile("[\\p{L}\\p{N} ()-]{2,100}");
  private static final Pattern SEARCH_TERM = Pattern.compile("[\\p{L}\\p{N}]+");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");
  private static final int MAX_QUERY_TERMS = 10;
  private static final RedisScript<Long> COUNT_REQUEST =
      RedisScript.of(
          """
          local n = redis.call('INCR', KEYS[1])
          if n == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
          return n
          """,
          Long.class);

  static final String DISABLED_REASON = "건물 정보 자동 조회를 사용할 수 없습니다. 직접 입력해 주세요.";
  static final String NOT_FOUND_REASON = "공식 자료에서 조회되지 않았습니다. 직접 입력해 주세요.";
  static final String NO_MATCH_REASON = "건물은 찾았으나 해당 동·호가 대장에 없습니다. 동·호를 확인하거나 직접 입력해 주세요.";
  static final String UNAVAILABLE_REASON = "건물 정보를 지금 조회할 수 없습니다. 직접 입력해 주세요.";
  static final String LIMITED_REASON = "공식 자료 조회 한도에 도달했습니다. 잠시 후 다시 시도하거나 직접 입력해 주세요.";

  private enum Provider {
    SEARCH,
    REGISTER
  }

  @FunctionalInterface
  private interface Terminal<R> {
    R of(Status status, String reason, Long retryAfterSeconds);
  }

  private final BuildingLookupSettings settings;
  private final BuildingAddressSearchClient searchClient;
  private final BuildingRegisterClient registerClient;
  private final StringRedisTemplate redis;
  private final RequestRateLimiter rateLimiter;
  private final Clock clock;
  private final BuildingLookupCache cache;
  private final Semaphore slots = new Semaphore(MAX_CONCURRENT_CALLS);

  @Autowired
  public PropertyBuildingLookupService(
      BuildingLookupSettings settings,
      BuildingAddressSearchClient searchClient,
      BuildingRegisterClient registerClient,
      StringRedisTemplate redis,
      RequestRateLimiter rateLimiter,
      Clock clock) {
    this(
        settings,
        searchClient,
        registerClient,
        redis,
        rateLimiter,
        clock,
        new BuildingLookupCache(clock));
  }

  PropertyBuildingLookupService(
      BuildingLookupSettings settings,
      BuildingAddressSearchClient searchClient,
      BuildingRegisterClient registerClient,
      StringRedisTemplate redis,
      RequestRateLimiter rateLimiter,
      Clock clock,
      BuildingLookupCache cache) {
    this.cache = cache;
    this.settings = settings;
    this.searchClient = searchClient;
    this.registerClient = registerClient;
    this.redis = redis;
    this.rateLimiter = rateLimiter;
    this.clock = clock;
  }

  public Candidates search(StaffPrincipal principal, String query) {
    return search(principal, query, 0);
  }

  public Candidates search(StaffPrincipal principal, String query, int page) {
    if (!settings.searchConfigured()) {
      return Candidates.empty(Status.LOOKUP_UNAVAILABLE, DISABLED_REASON, null, page);
    }
    String normalized = normalizeQuery(query);
    return execute(
        principal,
        Provider.SEARCH,
        KEY_PREFIX + "search:" + page + ":" + HmacSupport.sha256Hex(normalized),
        SEARCH_TTL,
        Candidates.class,
        permit -> searchClient.search(normalized, page, permit),
        (status, reason, retry) -> Candidates.empty(status, reason, retry, page));
  }

  public Register register(StaffPrincipal principal, String buildingKey) {
    if (!settings.registerConfigured()) {
      return Register.empty(Status.LOOKUP_UNAVAILABLE, DISABLED_REASON, null);
    }
    BuildingParcel parcel = parcel(buildingKey);
    return execute(
        principal,
        Provider.REGISTER,
        KEY_PREFIX + "register:" + buildingKey,
        REGISTER_TTL,
        Register.class,
        permit ->
            registerClient
                .titles(parcel, permit)
                .flatMap(
                    page ->
                        BuildingUpstream.ok(
                            Register.ok(BuildingAreaRules.ledgers(page.rows()), page.complete()))),
        Register::empty);
  }

  public Units units(StaffPrincipal principal, String buildingKey, String dongName) {
    if (!settings.registerConfigured()) {
      return Units.empty(Status.LOOKUP_UNAVAILABLE, DISABLED_REASON, null);
    }
    BuildingParcel parcel = parcel(buildingKey);
    String dong = blankToNull(dongName);
    return execute(
        principal,
        Provider.REGISTER,
        KEY_PREFIX + "units:" + buildingKey + ":" + digest(dong),
        REGISTER_TTL,
        Units.class,
        permit ->
            registerClient
                .areas(parcel, dong, null, permit)
                .flatMap(
                    page -> {
                      if (BuildingAreaRules.hasInconsistentUnitIdentity(page.rows())
                          || BuildingAreaRules.hasUncomparableDongRow(page.rows(), dong)) {
                        return BuildingUpstream.<Units>unavailable();
                      }
                      Units units = BuildingAreaRules.units(page.rows(), dong, page.complete());
                      if (units.items().isEmpty()) {
                        return page.complete()
                            ? BuildingUpstream.ok(Units.noMatch(units.dongNames(), NO_MATCH_REASON))
                            : BuildingUpstream.<Units>unavailable();
                      }
                      return BuildingUpstream.ok(units);
                    }),
        Units::empty);
  }

  public UnitAreas unitArea(
      StaffPrincipal principal,
      String buildingKey,
      String dongName,
      String unitName,
      String buildingName) {
    if (!settings.registerConfigured()) {
      return UnitAreas.empty(Status.LOOKUP_UNAVAILABLE, DISABLED_REASON, null);
    }
    BuildingParcel parcel = parcel(buildingKey);
    String dong = blankToNull(dongName);
    String unit = unitName.strip();
    String building = blankToNull(buildingName);
    return execute(
        principal,
        Provider.REGISTER,
        KEY_PREFIX + "unit-area:" + buildingKey + ":" + digest(dong, unit, building),
        REGISTER_TTL,
        UnitAreas.class,
        permit ->
            registerClient
                .areas(parcel, dong, unit, permit)
                .flatMap(
                    page -> {
                      if (!page.complete()
                          || BuildingAreaRules.hasInconsistentUnitIdentity(page.rows())
                          || BuildingAreaRules.hasUncomparableUnitRow(
                              page.rows(), dong, unit, building)
                          || BuildingAreaRules.hasUnreadableExclusiveArea(
                              page.rows(), dong, unit, building)) {
                        return BuildingUpstream.<UnitAreas>unavailable();
                      }
                      var areas = BuildingAreaRules.unitAreas(page.rows(), dong, unit, building);
                      return areas.isEmpty()
                          ? BuildingUpstream.ok(UnitAreas.noMatch(NO_MATCH_REASON))
                          : BuildingUpstream.ok(UnitAreas.ok(areas, page.complete()));
                    }),
        UnitAreas::empty);
  }

  private <R> R execute(
      StaffPrincipal principal,
      Provider provider,
      String cacheKey,
      Duration foundTtl,
      Class<R> type,
      Function<BooleanSupplier, BuildingUpstream<R>> loader,
      Terminal<R> terminal) {
    if (!withinRequestLimits(principal)) {
      return terminal.of(Status.LOOKUP_UNAVAILABLE, UNAVAILABLE_REASON, null);
    }
    String cached = readCache(cacheKey);
    if (ABSENT.equals(cached)) {
      return terminal.of(Status.NOT_FOUND, NOT_FOUND_REASON, null);
    }
    if (cached != null) {
      try {
        return BuildingUpstreamHttp.MAPPER.readValue(cached, type);
      } catch (RuntimeException ex) {
        log.warn("건물 조회 캐시 해석 실패 ({})", ex.getClass().getSimpleName());
      }
    }
    if (!slots.tryAcquire()) {
      throw BusinessException.rateLimited(2);
    }
    try {
      BuildingUpstream<R> upstream;
      try {
        upstream = loader.apply(() -> withinDailyLimit(provider));
      } catch (RuntimeException ex) {
        log.warn("건물 조회 처리 실패 ({})", ex.getClass().getSimpleName());
        return terminal.of(Status.LOOKUP_UNAVAILABLE, UNAVAILABLE_REASON, null);
      }
      return switch (upstream.outcome()) {
        case OK -> {
          if (cacheable(upstream.value())) {
            writeCache(
                cacheKey, upstream.value(), noMatch(upstream.value()) ? NO_MATCH_TTL : foundTtl);
          }
          yield upstream.value();
        }
        case EMPTY -> {
          writeCache(cacheKey, ABSENT, ABSENT_TTL);
          yield terminal.of(Status.NOT_FOUND, NOT_FOUND_REASON, null);
        }
        case LIMITED -> terminal.of(Status.RATE_LIMITED, LIMITED_REASON, null);
        case UNAVAILABLE -> terminal.of(Status.LOOKUP_UNAVAILABLE, UNAVAILABLE_REASON, null);
      };
    } finally {
      slots.release();
    }
  }

  private static boolean noMatch(Object value) {
    if (value instanceof Units units) {
      return units.items().isEmpty();
    }
    if (value instanceof UnitAreas areas) {
      return areas.items().isEmpty();
    }
    return false;
  }

  private static boolean cacheable(Object value) {
    if (value instanceof Units units) {
      return units.complete();
    }
    if (value instanceof Register register) {
      return register.complete();
    }
    return true;
  }

  private boolean withinRequestLimits(StaffPrincipal principal) {
    try {
      if (count(MEMBER_RATE, principal.membershipId().toString()) > MEMBER_RATE.limit()) {
        throw BusinessException.rateLimited(MEMBER_RATE.window().toSeconds());
      }
      if (count(OFFICE_RATE, principal.officeId().toString()) > OFFICE_RATE.limit()) {
        throw BusinessException.rateLimited(OFFICE_RATE.window().toSeconds());
      }
      return true;
    } catch (DataAccessException ex) {
      log.warn("건물 조회 한도 확인 실패 ({})", ex.getClass().getSimpleName());
      return false;
    }
  }

  private long count(RateLimitRule rule, String subject) {
    Long requests =
        redis.execute(
            COUNT_REQUEST,
            List.of(rateLimiter.bucketKey(rule, subject)),
            Long.toString(rule.window().toSeconds()));
    return requests == null ? Long.MAX_VALUE : requests;
  }

  private boolean withinDailyLimit(Provider provider) {
    String key =
        KEY_PREFIX
            + "daily:"
            + provider.name().toLowerCase(java.util.Locale.ROOT)
            + ":"
            + DAY.format(clock.instant().atZone(SEOUL));
    try {
      Long calls = redis.execute(COUNT_REQUEST, List.of(key), Long.toString(DAILY_COUNTER_SECONDS));
      return calls != null && calls <= settings.dailyUpstreamLimit();
    } catch (DataAccessException ex) {
      log.warn("건물 조회 일일 한도 확인 실패 ({})", ex.getClass().getSimpleName());
      return false;
    }
  }

  private String readCache(String key) {
    return cache.get(key);
  }

  private void writeCache(String key, Object value, Duration ttl) {
    try {
      String json =
          value instanceof String text
              ? text
              : BuildingUpstreamHttp.MAPPER.writeValueAsString(value);
      if (!cache.put(key, json, ttl)) {
        log.debug("건물 조회 결과가 캐시 상한을 넘어 캐시하지 않음");
      }
    } catch (RuntimeException ex) {
      log.warn("건물 조회 캐시 쓰기 실패 ({})", ex.getClass().getSimpleName());
    }
  }

  private static BuildingParcel parcel(String buildingKey) {
    return BuildingParcel.fromBuildingKey(buildingKey)
        .orElseThrow(
            () ->
                BusinessException.withFieldErrors(
                    ErrorCode.INVALID_REQUEST,
                    List.of(
                        new FieldErrorItem(
                            "buildingKey", FieldErrorCode.INVALID_VALUE, "조회할 수 없는 건물 식별값입니다."))));
  }

  static String normalizeQuery(String query) {
    String normalized =
        WHITESPACE
            .matcher(Normalizer.normalize(query, Normalizer.Form.NFKC).strip())
            .replaceAll(" ");
    if (!VALID_QUERY.matcher(normalized).matches()
        || normalized.codePoints().noneMatch(Character::isLetter)) {
      throw invalidQuery();
    }
    List<String> terms = SEARCH_TERM.matcher(normalized).results().map(m -> m.group()).toList();
    if (terms.size() > MAX_QUERY_TERMS
        || terms.stream()
            .noneMatch(
                term ->
                    term.codePointCount(0, term.length()) >= 2
                        && term.codePoints().anyMatch(Character::isLetter))) {
      throw invalidQuery();
    }
    return normalized;
  }

  private static BusinessException invalidQuery() {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(
            new FieldErrorItem(
                "query", FieldErrorCode.INVALID_VALUE, "도로명 또는 지번 주소를 두 글자 이상 입력해 주세요.")));
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }

  static String digest(String... parts) {
    return HmacSupport.sha256Hex(
        BuildingUpstreamHttp.MAPPER.writeValueAsString(Arrays.asList(parts)));
  }
}
