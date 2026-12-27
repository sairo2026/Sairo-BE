package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sairo.be.domain.property.service.BuildingRegisterClient.AreaRow;
import com.sairo.be.domain.property.service.BuildingRegisterClient.Page;
import com.sairo.be.domain.property.service.BuildingRegisterClient.TitleRow;
import java.net.SocketTimeoutException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class BuildingRegisterClientTest {

  private static final String BASE = "https://hub.example.test/service";
  private static final String HUB_KEY = "hubKeyFixture0123456789";
  private static final BuildingParcel PARCEL =
      new BuildingParcel("11680", "10300", "0", "0012", "0000");

  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private Logger logger;
  private MockRestServiceServer server;

  @BeforeEach
  void captureLogs() {
    logger = (Logger) LoggerFactory.getLogger(BuildingRegisterClient.class);
    logger.setLevel(Level.DEBUG);
    logs.start();
    logger.addAppender(logs);
  }

  @AfterEach
  void releaseLogs() {
    logger.detachAppender(logs);
  }

  private BuildingRegisterClient client(String key) {
    RestClient.Builder builder = RestClient.builder();
    server = MockRestServiceServer.bindTo(builder).build();
    var settings =
        new BuildingLookupSettings(
            true,
            key,
            "searchKeyFixture0123456",
            BASE,
            "https://juso.example.test",
            2000,
            3000,
            8000,
            8000);
    return new BuildingRegisterClient(settings, builder.build());
  }

  private static String item(int index) {
    return """
        {"rnum":%d,"sigunguCd":"11680","bjdongCd":"10300","platGbCd":"0","bun":"0012","ji":"0000",\
        "platPlc":"서울특별시 강남구 가상동 12번지","bldNm":"가상아파트","dongNm":"%d동","hoNm":"%d호","flrNoNm":"1층",\
        "exposPubuseGbCd":"1","exposPubuseGbCdNm":"전유","mainAtchGbCd":"0","mainAtchGbCdNm":"주건축물",\
        "mainPurpsCdNm":"공동주택","etcPurps":"아파트","area":84.97}"""
        .formatted(index, 100 + index, 1000 + index);
  }

  private static String page(int total, int pageNo, String items) {
    return """
        {"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},\
        "body":{"items":%s,"numOfRows":100,"pageNo":%d,"totalCount":%d}}}"""
        .formatted(items, pageNo, total);
  }

  private static String items(int from, int count) {
    return "{\"item\":["
        + IntStream.range(from, from + count)
            .mapToObj(BuildingRegisterClientTest::item)
            .collect(Collectors.joining(","))
        + "]}";
  }

  private static final String TITLE_BODY =
      """
      {"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},"body":{"items":{"item":[
      {"rnum":1,"platPlc":"서울특별시 강남구 가상동 12번지","newPlatPlc":"서울특별시 강남구 가상로 34",
       "bldNm":"가상아파트","dongNm":"101동","regstrKindCdNm":"집합","mainAtchGbCd":"0","mainAtchGbCdNm":"주건축물",
       "mainPurpsCdNm":"공동주택","etcPurps":"아파트","platArea":0,"totArea":12345.670,"archArea":3000.1,
       "useAprDay":"20090320","mgmBldrgstPk":"fixture-title-0001","ownrNm":"가상소유자","ownrAddr":"가상주소"}
      ]},"numOfRows":100,"pageNo":1,"totalCount":1}}}
      """;

  @Test
  void 표제부는_허용_필드만_읽고_소유자_정보는_버린다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("/getBrTitleInfo?")))
        .andExpect(method(HttpMethod.GET))
        .andExpect(
            requestTo(containsString("sigunguCd=11680&bjdongCd=10300&platGbCd=0&bun=0012&ji=0000")))
        .andExpect(requestTo(containsString("_type=json")))
        .andRespond(withSuccess(TITLE_BODY, MediaType.APPLICATION_JSON));

    var result = client.titles(PARCEL, () -> true);

    assertThat(result.outcome()).isEqualTo(BuildingUpstream.Outcome.OK);
    Page<TitleRow> page = result.value();
    assertThat(page.complete()).isTrue();
    TitleRow row = page.rows().get(0);
    assertThat(row.ledgerKey()).isEqualTo("fixture-title-0001");
    assertThat(row.landArea()).isEqualByComparingTo("0");
    assertThat(row.grossFloorArea()).isEqualByComparingTo("12345.67");
    assertThat(row.grossFloorArea().toPlainString()).isEqualTo("12345.67");
    assertThat(row.roadAddress()).isEqualTo("서울특별시 강남구 가상로 34");
    assertThat(row.jibunAddress()).isEqualTo("서울특별시 강남구 가상동 12번지");
    assertThat(page.toString()).doesNotContain("가상소유자").doesNotContain("가상주소");
    server.verify();
  }

  @Test
  void 항목이_하나면_객체로_오고_없으면_빈_문자열로_와도_읽는다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("/getBrExposPubuseAreaInfo?")))
        .andRespond(
            withSuccess(page(1, 1, "{\"item\":" + item(1) + "}"), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("/getBrExposPubuseAreaInfo?")))
        .andRespond(withSuccess(page(0, 1, "\"\""), MediaType.APPLICATION_JSON));

    assertThat(client.areas(PARCEL, null, null, () -> true).value().rows()).hasSize(1);
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.EMPTY);
  }

  @Test
  void 전유공용면적은_동과_호를_필터로_보내고_면적을_숫자로_읽는다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("/getBrExposPubuseAreaInfo?")))
        .andExpect(requestTo(containsString("dongNm=101%EB%8F%99")))
        .andExpect(requestTo(containsString("hoNm=1001%ED%98%B8")))
        .andRespond(
            withSuccess(page(1, 1, "{\"item\":[" + item(1) + "]}"), MediaType.APPLICATION_JSON));

    var result = client.areas(PARCEL, "101동", "1001호", () -> true);

    AreaRow row = result.value().rows().get(0);
    assertThat(row.area()).isEqualByComparingTo("84.97");
    assertThat(row.exposPubuseName()).isEqualTo("전유");
    server.verify();
  }

  @Test
  void 동과_호가_비어_있으면_필터를_보내지_않는다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(not(containsString("dongNm"))))
        .andRespond(withSuccess(page(0, 1, "\"\""), MediaType.APPLICATION_JSON));

    assertThat(client.areas(PARCEL, null, " ", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.EMPTY);
  }

  @Test
  void 총건수가_한_쪽을_넘으면_다음_쪽을_읽고_다_읽으면_완전하다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(withSuccess(page(130, 1, items(0, 100)), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("pageNo=2")))
        .andRespond(withSuccess(page(130, 2, items(100, 30)), MediaType.APPLICATION_JSON));

    var result = client.areas(PARCEL, null, null, () -> true);

    assertThat(result.value().rows()).hasSize(130);
    assertThat(result.value().complete()).isTrue();
    server.verify();
  }

  @Test
  void 쪽_수_상한에_닿으면_불완전으로_표시한다() {
    var client = client(HUB_KEY);
    for (int pageNo = 1; pageNo <= 5; pageNo++) {
      server
          .expect(requestTo(containsString("pageNo=" + pageNo)))
          .andRespond(
              withSuccess(
                  page(1000, pageNo, items(pageNo * 100, 100)), MediaType.APPLICATION_JSON));
    }

    var result = client.areas(PARCEL, null, null, () -> true);

    assertThat(result.value().rows()).hasSize(500);
    assertThat(result.value().complete()).isFalse();
    server.verify();
  }

  @Test
  void 호출마다_허가를_받고_거절되면_호출하지_않는다() {
    var client = client(HUB_KEY);

    assertThat(client.titles(PARCEL, () -> false).outcome())
        .isEqualTo(BuildingUpstream.Outcome.LIMITED);
    server.verify();
  }

  @Test
  void 디코딩_키의_특수문자는_한_번만_인코딩하고_이미_인코딩된_키는_다시_인코딩하지_않는다() {
    var plain = client("ab+cd/ef=gh0123456789");
    server
        .expect(requestTo(containsString("serviceKey=ab%2Bcd%2Fef%3Dgh0123456789&")))
        .andRespond(withSuccess(page(0, 1, "\"\""), MediaType.APPLICATION_JSON));
    plain.titles(PARCEL, () -> true);
    server.verify();

    var encoded = client("ab%2Bcd%2Fef%3Dgh0123456789");
    server
        .expect(requestTo(containsString("serviceKey=ab%2Bcd%2Fef%3Dgh0123456789&")))
        .andRespond(withSuccess(page(0, 1, "\"\""), MediaType.APPLICATION_JSON));
    encoded.titles(PARCEL, () -> true);
    server.verify();
  }

  @Test
  void 게이트웨이_인증_오류는_조회불가로_한도_초과는_한도로_구분한다() {
    var client = client(HUB_KEY);
    server
        .expect(ExpectedCount.once(), requestTo(containsString("/getBrTitleInfo")))
        .andRespond(
            withStatus(HttpStatus.FORBIDDEN)
                .contentType(MediaType.APPLICATION_JSON)
                .body(gateway("30")));
    server
        .expect(ExpectedCount.once(), requestTo(containsString("/getBrTitleInfo")))
        .andRespond(
            withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).body(gateway("22")));
    server
        .expect(ExpectedCount.once(), requestTo(containsString("/getBrTitleInfo")))
        .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("slow down"));

    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.LIMITED);
    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.LIMITED);
  }

  private static String gateway(String code) {
    return """
        {"OpenAPI_ServiceResponse":{"cmmMsgHeader":{"errMsg":"SERVICE ERROR","returnAuthMsg":"fixture","returnReasonCode":"%s"}}}"""
        .formatted(code);
  }

  @Test
  void 결과_코드가_정상이_아니거나_본문이_JSON이_아니면_조회불가이며_없음으로_바꾸지_않는다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("/getBrTitleInfo")))
        .andRespond(
            withSuccess(
                "{\"response\":{\"header\":{\"resultCode\":\"99\",\"resultMsg\":\"ERROR\"}}}",
                MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("/getBrTitleInfo")))
        .andRespond(withSuccess("<OpenAPI_ServiceResponse/>", MediaType.APPLICATION_XML));
    server
        .expect(requestTo(containsString("/getBrTitleInfo")))
        .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR).body("fail"));

    for (int i = 0; i < 3; i++) {
      assertThat(client.titles(PARCEL, () -> true).outcome())
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 읽기_시간_초과나_연결_오류는_조회불가이고_로그와_예외에_키가_남지_않는다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("/getBrTitleInfo")))
        .andRespond(withException(new SocketTimeoutException("read timed out " + HUB_KEY)));
    server
        .expect(requestTo(containsString("/getBrTitleInfo")))
        .andRespond(withStatus(HttpStatus.FORBIDDEN).body("<html>" + HUB_KEY + "</html>"));

    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);

    assertThat(logs.list).isNotEmpty();
    assertThat(logs.list)
        .allSatisfy(
            event -> {
              assertThat(event.getFormattedMessage()).doesNotContain(HUB_KEY);
              assertThat(event.getThrowableProxy()).isNull();
            });
  }

  @Test
  void 응답이_숫자가_아닌_면적이나_음수_면적은_값_없음으로_읽는다() {
    assertThat(BuildingRegisterClient.decimal("abc")).isNull();
    assertThat(BuildingRegisterClient.decimal("-1")).isNull();
    assertThat(BuildingRegisterClient.decimal(null)).isNull();
    assertThat(BuildingRegisterClient.decimal("84.9700").toPlainString()).isEqualTo("84.97");
    assertThat(BuildingRegisterClient.decimal("1.0E3")).isNull();
    assertThat(BuildingRegisterClient.decimal("1e999999999")).isNull();
    assertThat(BuildingRegisterClient.decimal("1".repeat(33))).isNull();
    assertThat(BuildingRegisterClient.decimal("1000").toPlainString()).isEqualTo("1000");
    assertThat(BuildingRegisterClient.decimal("0.00").toPlainString()).isEqualTo("0");
  }

  @Test
  void 총건수가_없거나_숫자가_아니거나_음수면_없음이_아니라_조회불가이고_캐시할_결과가_아니다() {
    var client = client(HUB_KEY);
    for (String body :
        java.util.List.of(
            "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":\"\"}}}",
            "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":\"\",\"totalCount\":\"abc\"}}}",
            "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":\"\",\"totalCount\":-1}}}",
            "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":\"\",\"totalCount\":{}}}}",
            "{\"response\":{\"header\":{\"resultCode\":\"00\"}}}")) {
      server.reset();
      server
          .expect(requestTo(containsString("/getBrTitleInfo")))
          .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
      assertThat(client.titles(PARCEL, () -> true).outcome())
          .as(body)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 총건수가_있는데_항목이_없거나_뒤_쪽이_비면_일부만으로_완전하다고_하지_않고_조회불가다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("/getBrTitleInfo")))
        .andRespond(withSuccess(page(5, 1, "\"\""), MediaType.APPLICATION_JSON));
    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);

    server.reset();
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(withSuccess(page(150, 1, items(0, 100)), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("pageNo=2")))
        .andRespond(withSuccess(page(150, 2, "\"\""), MediaType.APPLICATION_JSON));
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);

    server.reset();
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(withSuccess(page(150, 1, items(0, 100)), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("pageNo=2")))
        .andRespond(
            withSuccess(
                "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":\"\"}}}",
                MediaType.APPLICATION_JSON));
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
  }

  @Test
  void 쪽마다_총건수가_다르거나_응답_쪽_번호가_요청과_다르거나_같은_쪽이_반복되면_조회불가다() {
    var client = client(HUB_KEY);
    String noPageNo =
        "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":"
            + items(100, 50)
            + ",\"totalCount\":150}}}";
    java.util.List<String> secondPages =
        java.util.List.of(
            page(120, 2, items(100, 20)),
            page(150, 1, items(100, 50)),
            page(150, 3, items(100, 50)),
            noPageNo,
            page(150, 2, items(0, 100)));
    for (String second : secondPages) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(withSuccess(page(150, 1, items(0, 100)), MediaType.APPLICATION_JSON));
      server
          .expect(requestTo(containsString("pageNo=2")))
          .andRespond(withSuccess(second, MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(second)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 배열에_null이나_객체가_아닌_항목이_섞이면_일부만_믿지_않고_조회불가다() {
    var client = client(HUB_KEY);
    for (String element : java.util.List.of("null", "\"x\"", "7", "[]")) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(
              withSuccess(
                  page(2, 1, "{\"item\":[" + item(1) + "," + element + "]}"),
                  MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(element)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 앞선_쪽의_내용이_몇_쪽_뒤에_반복되거나_한_쪽_안에서_같은_항목이_반복되면_조회불가다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(withSuccess(page(300, 1, items(0, 100)), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("pageNo=2")))
        .andRespond(withSuccess(page(300, 2, items(100, 100)), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("pageNo=3")))
        .andRespond(withSuccess(page(300, 3, items(0, 100)), MediaType.APPLICATION_JSON));
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);

    server.reset();
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(
            withSuccess(
                page(2, 1, "{\"item\":[" + item(1) + "," + item(1) + "]}"),
                MediaType.APPLICATION_JSON));
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
  }

  @Test
  void 총건수가_0인데_항목이_함께_오면_없음이_아니라_조회불가이고_항목이_정확히_비었을_때만_없음이다() {
    var client = client(HUB_KEY);
    for (String items :
        java.util.List.of("{\"item\":[" + item(1) + "]}", "{\"item\":" + item(1) + "}", "\"x\"")) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(withSuccess(page(0, 1, items), MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(items)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
    for (String items : java.util.List.of("\"\"", "{}", "{\"item\":[]}", "{\"item\":\"\"}", "[]")) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(withSuccess(page(0, 1, items), MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(items)
          .isEqualTo(BuildingUpstream.Outcome.EMPTY);
    }
  }

  @Test
  void 유효하지_않은_행이_하나라도_있으면_다른_행이_정상이어도_응답_전체가_조회불가다() {
    var client = client(HUB_KEY);
    String unreadableKind =
        item(2)
            .replace("\"exposPubuseGbCd\":\"1\"", "\"exposPubuseGbCd\":\"9\"")
            .replace("\"exposPubuseGbCdNm\":\"전유\"", "\"exposPubuseGbCdNm\":\"기타\"");
    String noArea = item(2).replace(",\"area\":84.97", "");
    String badArea = item(2).replace("\"area\":84.97", "\"area\":\"abc\"");
    String negativeArea = item(2).replace("\"area\":84.97", "\"area\":-3");
    String noUnit = item(2).replace("\"hoNm\":\"1002호\",", "");
    for (String bad :
        java.util.List.of("{}", unreadableKind, noArea, badArea, negativeArea, noUnit)) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(
              withSuccess(
                  page(2, 1, "{\"item\":[" + item(1) + "," + bad + "]}"),
                  MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, "101동", "1001호", () -> true).outcome())
          .as(bad)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 양수_총건수에_빈_객체_항목만_오면_없음이_아니라_조회불가다() {
    var client = client(HUB_KEY);
    for (String items : java.util.List.of("{\"item\":{}}", "{\"item\":[{}]}")) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(withSuccess(page(1, 1, items), MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(items)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(withSuccess(page(1, 1, items), MediaType.APPLICATION_JSON));
      assertThat(client.titles(PARCEL, () -> true).outcome())
          .as(items)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 응답_순번만_다른_같은_행은_중복으로_보고_조회불가다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(
            withSuccess(
                page(
                    2,
                    1,
                    "{\"item\":["
                        + item(1)
                        + ","
                        + item(1).replace("\"rnum\":1", "\"rnum\":2")
                        + "]}"),
                MediaType.APPLICATION_JSON));
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);

    server.reset();
    String title = TITLE_BODY.replace("\"totalCount\":1", "\"totalCount\":2");
    String row = title.substring(title.indexOf("{\"rnum\""), title.indexOf("\n]}"));
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(
            withSuccess(
                title.replace(row, row + "," + row.replace("\"rnum\":1", "\"rnum\":2")),
                MediaType.APPLICATION_JSON));
    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
  }

  @Test
  void 구분_코드와_이름이_서로_다르면_그_응답_전체가_조회불가다() {
    var client = client(HUB_KEY);
    String commonCodeExclusiveName =
        item(2).replace("\"exposPubuseGbCd\":\"1\"", "\"exposPubuseGbCd\":\"2\"");
    String attachedCodeMainName =
        item(2).replace("\"mainAtchGbCd\":\"0\"", "\"mainAtchGbCd\":\"1\"");
    String unknownCodeExclusiveName =
        item(2).replace("\"exposPubuseGbCd\":\"1\"", "\"exposPubuseGbCd\":\"9\"");
    for (String bad :
        java.util.List.of(
            commonCodeExclusiveName, attachedCodeMainName, unknownCodeExclusiveName)) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(
              withSuccess(
                  page(2, 1, "{\"item\":[" + item(1) + "," + bad + "]}"),
                  MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(bad)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
    server.reset();
    String title = TITLE_BODY.replace("\"mainAtchGbCd\":\"0\"", "\"mainAtchGbCd\":\"1\"");
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(withSuccess(title, MediaType.APPLICATION_JSON));
    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
  }

  @Test
  void 분류에_영향이_없는_보조_필드만_빠진_같은_행도_중복으로_보고_조회불가다() {
    var client = client(HUB_KEY);
    String withoutKindName = item(1).replace(",\"exposPubuseGbCdNm\":\"전유\"", "");
    String withoutAttachName = item(1).replace(",\"mainAtchGbCdNm\":\"주건축물\"", "");
    for (String twin : java.util.List.of(withoutKindName, withoutAttachName)) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(
              withSuccess(
                  page(2, 1, "{\"item\":[" + item(1) + "," + twin + "]}"),
                  MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(twin)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 표제부_면적_값이_있는데_읽을_수_없으면_조회불가이고_비어_있거나_0이면_정상_행이다() {
    var client = client(HUB_KEY);
    for (String bad : java.util.List.of("\"abc\"", "-5")) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(
              withSuccess(
                  TITLE_BODY.replace("\"totArea\":12345.670", "\"totArea\":" + bad),
                  MediaType.APPLICATION_JSON));
      assertThat(client.titles(PARCEL, () -> true).outcome())
          .as(bad)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(
              withSuccess(
                  TITLE_BODY.replace("\"platArea\":0", "\"platArea\":" + bad),
                  MediaType.APPLICATION_JSON));
      assertThat(client.titles(PARCEL, () -> true).outcome())
          .as(bad)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
    for (String good : java.util.List.of("\"\"", "0")) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(
              withSuccess(
                  TITLE_BODY.replace("\"totArea\":12345.670", "\"totArea\":" + good),
                  MediaType.APPLICATION_JSON));
      var result = client.titles(PARCEL, () -> true);
      assertThat(result.outcome()).as(good).isEqualTo(BuildingUpstream.Outcome.OK);
    }
  }

  @Test
  void 총건수만_0이고_항목_컨테이너가_없거나_null이면_없음이_아니라_조회불가다() {
    var client = client(HUB_KEY);
    for (String body :
        java.util.List.of(
            "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"pageNo\":1,\"totalCount\":0}}}",
            "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":null,\"pageNo\":1,\"totalCount\":0}}}",
            page(0, 1, "{\"item\":null}"))) {
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(body)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
      server.reset();
      server
          .expect(requestTo(containsString("pageNo=1")))
          .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
      assertThat(client.titles(PARCEL, () -> true).outcome())
          .as(body)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  private void expectBody(String body) {
    server.reset();
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
  }

  @Test
  void 총건수가_0인데_빈_행_객체가_오거나_응답에_같은_키가_두_번_있으면_조회불가다() {
    var client = client(HUB_KEY);
    for (String body :
        java.util.List.of(
            page(0, 1, "{\"item\":{}}"),
            page(0, 1, "{\"item\":[{}]}"),
            "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":"
                + items(1, 1)
                + ",\"items\":\"\",\"pageNo\":1,\"totalCount\":1}}}",
            "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":\"\","
                + "\"pageNo\":1,\"totalCount\":0,\"totalCount\":1}}}")) {
      expectBody(body);
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(body)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 쪽별_항목_수가_요청한_크기와_모순이면_누적_건수가_맞아도_조회불가다() {
    var client = client(HUB_KEY);
    server
        .expect(requestTo(containsString("pageNo=1")))
        .andRespond(withSuccess(page(150, 1, items(0, 50)), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("pageNo=2")))
        .andRespond(withSuccess(page(150, 2, items(50, 100)), MediaType.APPLICATION_JSON));
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
  }

  @Test
  void 응답_행의_필지_코드가_요청과_다르면_조회불가이고_숫자_표기_차이는_같은_값으로_본다() {
    var client = client(HUB_KEY);
    for (String field :
        java.util.List.of(
            "\"sigunguCd\":\"11680\"|\"sigunguCd\":\"99999\"",
            "\"bun\":\"0012\"|\"bun\":\"0013\"",
            "\"ji\":\"0000\"|\"ji\":1",
            "\"platGbCd\":\"0\"|\"platGbCd\":\"1\"",
            "\"bjdongCd\":\"10300\"|\"bjdongCd\":true",
            "12번지|13번지")) {
      String[] change = field.split("\\|");
      expectBody(page(1, 1, "{\"item\":" + item(1).replace(change[0], change[1]) + "}"));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(field)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
    expectBody(
        page(
            1,
            1,
            "{\"item\":"
                + item(1)
                    .replace("\"sigunguCd\":\"11680\"", "\"sigunguCd\":11680")
                    .replace("\"bun\":\"0012\"", "\"bun\":12")
                    .replace("\"ji\":\"0000\"", "\"ji\":0")
                    .replace("\"platGbCd\":\"0\"", "\"platGbCd\":0")
                + "}"));
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.OK);
  }

  @Test
  void 호를_식별하는_이름이나_층이_문자열도_숫자도_아니면_응답_전체가_조회불가다() {
    var client = client(HUB_KEY);
    for (String bad :
        java.util.List.of(
            item(1).replace("\"dongNm\":\"101동\"", "\"dongNm\":true"),
            item(1).replace("\"hoNm\":\"1001호\"", "\"hoNm\":{\"a\":1}"),
            item(1).replace("\"flrNoNm\":\"1층\"", "\"flrNoNm\":[1]"),
            item(1).replace("\"bldNm\":\"가상아파트\"", "\"bldNm\":false"))) {
      expectBody(page(1, 1, "{\"item\":" + bad + "}"));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(bad)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 면적_값이_지수_표기이거나_자릿수가_너무_길면_할당_없이_조회불가다() {
    var client = client(HUB_KEY);
    for (String area :
        java.util.List.of(
            "\"1e999999999\"",
            "1e999999999",
            "\"1E+9\"",
            "\"" + "7".repeat(33) + "\"",
            "0." + "0".repeat(40) + "1")) {
      expectBody(page(1, 1, "{\"item\":" + item(1).replace("84.97", area) + "}"));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(area)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
    expectBody(page(1, 1, "{\"item\":" + item(1) + "}"));
    assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.OK);
  }

  private static String withoutParcelCodes(String row) {
    return row.replaceAll("\"(sigunguCd|bjdongCd|platGbCd|bun|ji)\":\"[0-9]*\",", "");
  }

  @Test
  void 필지_코드가_없는_행은_지번_주소의_끝_번지로_요청_필지와_대조하고_지원하지_않는_표기는_조회불가다() {
    var client = client(HUB_KEY);
    String base = withoutParcelCodes(item(1));
    for (String address : java.util.List.of("12번지", "12", "12 번지", "12-0", "12-0번지", "  12번지  ")) {
      expectBody(page(1, 1, "{\"item\":" + base.replace("12번지", address) + "}"));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(address)
          .isEqualTo(BuildingUpstream.Outcome.OK);
    }
    for (String address :
        java.util.List.of("13번지", "12-3번지", "12-3", "120", "12번지 가상빌딩", "가상동", "산12번지")) {
      expectBody(page(1, 1, "{\"item\":" + base.replace("12번지", address) + "}"));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(address)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 필지_코드도_주소도_없거나_본번만_있고_주소가_없는_행은_조회불가다() {
    var client = client(HUB_KEY);
    String base = withoutParcelCodes(item(1));
    String noAddress = base.replace("\"platPlc\":\"서울특별시 강남구 가상동 12번지\",", "");
    String onlyBun = noAddress.replace("{\"rnum\":1,", "{\"rnum\":1,\"bun\":\"0012\",");
    for (String row : java.util.List.of(noAddress, onlyBun)) {
      expectBody(page(1, 1, "{\"item\":" + row + "}"));
      assertThat(client.areas(PARCEL, null, null, () -> true).outcome())
          .as(row)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 표제부도_코드가_없으면_주소의_번지로_대조해_다르면_조회불가다() {
    var client = client(HUB_KEY);
    expectBody(TITLE_BODY.replace("가상동 12번지", "가상동 13번지"));
    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    expectBody(TITLE_BODY.replace("\"platPlc\":\"서울특별시 강남구 가상동 12번지\",", ""));
    assertThat(client.titles(PARCEL, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    expectBody(TITLE_BODY);
    assertThat(client.titles(PARCEL, () -> true).outcome()).isEqualTo(BuildingUpstream.Outcome.OK);
  }
}
