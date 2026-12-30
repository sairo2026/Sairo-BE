package com.sairo.be.domain.property.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import io.swagger.v3.oas.annotations.media.Schema;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteErrorCode;

@Profile("!migrate")
@Service
public class PropertyAddressCatalog {

  private static final Logger log = LoggerFactory.getLogger(PropertyAddressCatalog.class);
  private static final int APPLICATION_ID = 1396787538;
  private static final int SCHEMA_VERSION = 1;
  private static final int RESULT_LIMIT = 20;
  private static final int CANDIDATE_LIMIT = 100;
  private static final long SEARCH_BUDGET_NANOS = Duration.ofMillis(450).toNanos();
  private static final Pattern VALID_QUERY = Pattern.compile("[\\p{L}\\p{N} ()-]{2,100}");
  private static final Pattern SEARCH_TERM = Pattern.compile("[\\p{L}\\p{N}]+");
  private static final Pattern ADDRESS_NUMBER =
      Pattern.compile("(?:^| +)(산 *)?([0-9]+)(?: *- *([0-9]+))?$");
  private static final Pattern LEADING_ZEROS = Pattern.compile("^0+(?!$)");
  private static final RateLimitRule SEARCH_RATE =
      RateLimitRule.of("PROPERTY_ADDRESS_SEARCH_MEMBER", 60, Duration.ofMinutes(1));
  private static final RedisScript<Long> COUNT_REQUEST =
      RedisScript.of(
          """
          local n = redis.call('INCR', KEYS[1])
          if n == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
          return n
          """,
          Long.class);
  private static final String SEARCH_SQL =
      """
      WITH road_matches AS (
        SELECT rowid FROM address_fts
        WHERE address_fts MATCH ?%s
        ORDER BY rowid LIMIT 100
      ), lot_matches AS (
        SELECT rowid FROM address_fts
        WHERE address_fts MATCH ?%s
        ORDER BY rowid LIMIT 100
      ), candidates AS (
        SELECT rowid, 1 AS road_match FROM road_matches
        UNION ALL SELECT rowid, 0 FROM lot_matches
      ), matching_rows AS (
        SELECT rowid, max(road_match) AS road_match FROM candidates GROUP BY rowid
      )
      SELECT a.building_id, a.road_address,
             CASE WHEN m.road_match = 1 THEN a.jibun_address ELSE f.jibun_address END AS jibun_address
      FROM matching_rows m JOIN address_fts f ON f.rowid = m.rowid
      JOIN address a ON a.building_id = f.building_id
      ORDER BY m.rowid LIMIT 100
      """;
  private static final String QUERY = SEARCH_SQL.formatted("", "");
  private static final String NUMBERED_QUERY =
      SEARCH_SQL.formatted(" AND road_address GLOB ?", " AND jibun_address GLOB ?");

  public record Address(String roadAddress, String jibunAddress) {}

  public record Result(
      boolean available,
      List<Address> items,
      @Schema(description = "제한 시간이나 최대 건수에 걸려 빠진 주소가 있을 수 있으면 참이다.") boolean incomplete) {

    Result(boolean available, List<Address> items) {
      this(available, items, false);
    }
  }

  private record Search(String terms, String number) {
    String in(String column) {
      return column + " : (" + terms + ")";
    }
  }

  private final String jdbcUrl;
  private final StringRedisTemplate redis;
  private final RequestRateLimiter rateLimiter;
  private final LongSupplier nanoTime;
  private final Semaphore searchSlots = new Semaphore(4);

  @Autowired
  public PropertyAddressCatalog(
      @Value("${sairo.property.address-catalog-path:}") String catalogPath,
      StringRedisTemplate redis,
      RequestRateLimiter rateLimiter) {
    this(catalogPath, redis, rateLimiter, System::nanoTime);
  }

  PropertyAddressCatalog(
      String catalogPath,
      StringRedisTemplate redis,
      RequestRateLimiter rateLimiter,
      LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
    this.redis = redis;
    this.rateLimiter = rateLimiter;
    this.jdbcUrl = catalogPath.isBlank() ? null : catalogUrl(Path.of(catalogPath));
  }

  public Result search(Long membershipId, String query) {
    if (jdbcUrl == null) {
      return unavailable();
    }
    Search search = parseSearch(query);
    Long requests;
    try {
      requests =
          redis.execute(
              COUNT_REQUEST,
              List.of(rateLimiter.bucketKey(SEARCH_RATE, membershipId.toString())),
              Long.toString(SEARCH_RATE.window().toSeconds()));
    } catch (DataAccessException ex) {
      log.warn("기본 주소 검색 한도 확인 실패 ({})", ex.getClass().getSimpleName());
      return unavailable();
    }
    if (requests == null) {
      return unavailable();
    }
    if (requests > SEARCH_RATE.limit() || !searchSlots.tryAcquire()) {
      throw BusinessException.rateLimited(requests > SEARCH_RATE.limit() ? 60 : 2);
    }
    Map<String, Address> matches = new LinkedHashMap<>();
    try (var connection = DriverManager.getConnection(jdbcUrl)) {
      long beganAt = nanoTime.getAsLong();
      ProgressHandler.setHandler(
          connection,
          4096,
          new ProgressHandler() {
            @Override
            protected int progress() {
              return nanoTime.getAsLong() - beganAt >= SEARCH_BUDGET_NANOS ? 1 : 0;
            }
          });
      boolean more = searchCatalog(connection, search, matches);
      return new Result(true, List.copyOf(matches.values()), more);
    } catch (SQLException ex) {
      if (ex.getErrorCode() == SQLiteErrorCode.SQLITE_INTERRUPT.code) {
        log.warn("기본 주소 카탈로그 조회 시간 초과");
        return new Result(!matches.isEmpty(), List.copyOf(matches.values()), true);
      }
      log.warn("기본 주소 카탈로그 조회 실패 (SQLState {})", ex.getSQLState());
      return unavailable();
    } finally {
      searchSlots.release();
    }
  }

  private static boolean searchCatalog(
      Connection connection, Search search, Map<String, Address> matches) throws SQLException {
    try (var statement =
        connection.prepareStatement(search.number() == null ? QUERY : NUMBERED_QUERY)) {
      String road = search.in("road_address");
      String lot = search.in("jibun_address");
      if (search.number() == null) {
        statement.setString(1, road);
        statement.setString(2, lot);
      } else {
        String suffix = "* " + search.number();
        statement.setString(1, road);
        statement.setString(2, suffix);
        statement.setString(3, lot);
        statement.setString(4, suffix);
      }
      try (var rows = statement.executeQuery()) {
        int read = 0;
        while (rows.next()) {
          read++;
          String building = rows.getString("building_id");
          if (matches.containsKey(building)) {
            continue;
          }
          if (matches.size() == RESULT_LIMIT) {
            return true;
          }
          matches.put(
              building,
              new Address(rows.getString("road_address"), rows.getString("jibun_address")));
        }
        return read >= CANDIDATE_LIMIT;
      }
    }
  }

  private static Search parseSearch(String query) {
    String normalized = Normalizer.normalize(query, Normalizer.Form.NFKC).strip();
    if (!VALID_QUERY.matcher(normalized).matches()
        || normalized.codePoints().noneMatch(Character::isLetter)) {
      throw invalidQuery();
    }
    var number = ADDRESS_NUMBER.matcher(normalized);
    if (!number.find()) {
      if (Character.isDigit(normalized.codePointBefore(normalized.length()))) {
        throw invalidQuery();
      }
      return new Search(searchTerms(normalized, 10), null);
    }
    String addressText = normalized.substring(0, number.start());
    if (addressText.codePoints().noneMatch(Character::isLetter)) {
      throw invalidQuery();
    }
    String suffix = (number.group(1) == null ? "" : "산") + stripNumberLeadingZeros(number.group(2));
    if (number.group(3) != null) {
      suffix += "-" + stripNumberLeadingZeros(number.group(3));
    }
    return new Search(searchTerms(addressText, 8) + " AND \"" + suffix + "\"", suffix);
  }

  private static String stripNumberLeadingZeros(String number) {
    return LEADING_ZEROS.matcher(number).replaceFirst("");
  }

  private static String searchTerms(String text, int maxTerms) {
    List<String> terms = SEARCH_TERM.matcher(text).results().map(match -> match.group()).toList();
    if (terms.size() > maxTerms
        || terms.stream()
            .noneMatch(
                term ->
                    term.codePointCount(0, term.length()) >= 2
                        && term.codePoints().anyMatch(Character::isLetter))) {
      throw invalidQuery();
    }
    return terms.stream()
        .map(
            term ->
                "\"" + term + "\"" + (term.codePoints().allMatch(Character::isDigit) ? "" : "*"))
        .collect(Collectors.joining(" AND "));
  }

  private static BusinessException invalidQuery() {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(
            new FieldErrorItem(
                "query", FieldErrorCode.INVALID_VALUE, "도로명 또는 지번 기본 주소를 입력해 주세요.")));
  }

  private static Result unavailable() {
    return new Result(false, List.of());
  }

  private static String catalogUrl(Path path) {
    if (!path.isAbsolute() || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalStateException("기본 주소 카탈로그에 읽을 수 있는 절대 파일 경로가 필요합니다.");
    }
    String url = "jdbc:sqlite:" + path.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var connection = DriverManager.getConnection(url)) {
      if (pragma(connection, "PRAGMA application_id") != APPLICATION_ID
          || pragma(connection, "PRAGMA user_version") != SCHEMA_VERSION) {
        throw new IllegalStateException("기본 주소 카탈로그의 스키마가 맞지 않습니다.");
      }
      searchCatalog(connection, new Search("\"확인\"", null), new LinkedHashMap<>());
      return url;
    } catch (SQLException ex) {
      throw new IllegalStateException("기본 주소 카탈로그를 열 수 없습니다.");
    }
  }

  private static int pragma(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }
}
