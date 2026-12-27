package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.SocketTimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class BuildingAddressSearchClientTest {

  private static final String BASE = "https://juso.example.test/link";
  private static final String SEARCH_KEY = "searchKeyFixture0123456";
  private static final String KEY_A = "4183031021" + "1" + "0066" + "0000" + "007779";
  private static final String KEY_B = "4183031021" + "1" + "0071" + "0001" + "001001";
  private static final String KEY_MOUNTAIN = "4183031021" + "2" + "0071" + "0001" + "001001";

  private MockRestServiceServer server;

  private BuildingAddressSearchClient client() {
    RestClient.Builder builder = RestClient.builder();
    server = MockRestServiceServer.bindTo(builder).build();
    var settings =
        new BuildingLookupSettings(
            true,
            "hubKeyFixture0123456789",
            SEARCH_KEY,
            "https://hub.example.test",
            BASE,
            2000,
            3000,
            8000,
            8000);
    return new BuildingAddressSearchClient(settings, builder.build());
  }

  private static String juso(String key, String admCd, String jibun, String buildingName) {
    return """
        {"roadAddr":"경기도 가상군 가상로 912 (가상면)","roadAddrPart1":"경기도 가상군 가상로 912",\
        "roadAddrPart2":"(가상면)","jibunAddr":"%s","engAddr":"","zipNo":"12345","admCd":"%s",\
        "rnMgtSn":"fixture-road","bdMgtSn":"%s","bdNm":"%s"}"""
        .formatted(jibun, admCd, key, buildingName);
  }

  private static String response(String code, String total, String jusoArray) {
    return """
        {"results":{"common":{"totalCount":"%s","currentPage":"1","countPerPage":"10",\
        "errorCode":"%s","errorMessage":"fixture"},"juso":%s}}"""
        .formatted(total, code, jusoArray);
  }

  @Test
  void 다음_페이지는_중복_제거가_끝난_후보_수가_아니라_원본_행으로_판단한다() {
    var client = client();
    String one = juso(KEY_A, "4183031021", "경기도 가상군 가상면 66", "가상빌딩");
    String two = juso(KEY_B, "4183031021", "경기도 가상군 가상면 71-1", "가상빌딩");
    String first = response("0", "11", "[" + (one + ",").repeat(9) + one + "]");
    String last =
        response("0", "11", "[" + two + "]")
            .replace("\"currentPage\":\"1\"", "\"currentPage\":\"2\"");
    server
        .expect(requestTo(containsString("currentPage=1&")))
        .andRespond(withSuccess(first, MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("currentPage=2&")))
        .andRespond(withSuccess(last, MediaType.APPLICATION_JSON));
    var start = client.search("가상로", 0, () -> true).value();
    assertThat(start.items()).hasSize(1);
    assertThat(start.hasNext()).isTrue();
    assertThat(start.page()).isZero();
    var end = client.search("가상로", 1, () -> true).value();
    assertThat(end.items().getFirst().buildingKey()).isEqualTo(KEY_B);
    assertThat(end.hasNext()).isFalse();
    assertThat(end.page()).isEqualTo(1);
    server.verify();
  }

  @Test
  void 첫_페이지가_모두_지원하지_않는_필지여도_다음_페이지를_조회할_수_있다() {
    var client = client();
    String one = juso(KEY_MOUNTAIN, "4183031021", "가상면 산71-1", "산건물");
    String two = juso(KEY_B, "4183031021", "경기도 가상군 가상면 71-1", "가상빌딩");
    String first = response("0", "11", "[" + (one + ",").repeat(9) + one + "]");
    String last =
        response("0", "11", "[" + two + "]")
            .replace("\"currentPage\":\"1\"", "\"currentPage\":\"2\"");
    server
        .expect(requestTo(containsString("currentPage=1&")))
        .andRespond(withSuccess(first, MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("currentPage=2&")))
        .andRespond(withSuccess(last, MediaType.APPLICATION_JSON));
    var start = client.search("가상로", 0, () -> true).value();
    assertThat(start.items()).isEmpty();
    assertThat(start.hasNext()).isTrue();
    assertThat(start.page()).isZero();
    var end = client.search("가상로", 1, () -> true).value();
    assertThat(end.items().getFirst().buildingKey()).isEqualTo(KEY_B);
    assertThat(end.hasNext()).isFalse();
    assertThat(end.page()).isEqualTo(1);
    server.verify();
  }

  @Test
  void 페이지_불일치와_누락은_조회불가이고_범위_밖은_빈_결과다() {
    var client = client();
    String one = juso(KEY_A, "4183031021", "경기도 가상군 가상면 66", "가상빌딩");
    String wrong = response("0", "1", "[" + one + "]");
    String shortPage =
        response("0", "12", "[" + one + "]")
            .replace("\"currentPage\":\"1\"", "\"currentPage\":\"2\"");
    String beyond =
        response("0", "10", "[]").replace("\"currentPage\":\"1\"", "\"currentPage\":\"2\"");
    for (String body : java.util.List.of(wrong, shortPage, beyond)) {
      server
          .expect(requestTo(containsString("currentPage=2&")))
          .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }
    assertThat(client.search("가상로", 1, () -> false).outcome())
        .isEqualTo(BuildingUpstream.Outcome.LIMITED);
    for (int i = 0; i < 2; i++) {
      assertThat(client.search("가상로", 1, () -> true).outcome())
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
    assertThat(client.search("가상로", 1, () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.EMPTY);
    server.verify();
  }

  @Test
  void 후보는_건물관리번호와_주소만_담고_중복과_해석할_수_없는_항목은_버린다() {
    var client = client();
    String body =
        response(
            "0",
            "5",
            "["
                + juso(KEY_A, "4183031021", "경기도 가상군 가상면 66", "가상빌딩")
                + ","
                + juso(KEY_A, "4183031021", "경기도 가상군 가상면 66", "가상빌딩")
                + ","
                + juso(KEY_B, "4183031021", "경기도 가상군 가상면 71-1", "")
                + ","
                + juso(KEY_MOUNTAIN, "4183031021", "경기도 가상군 가상면 산71-1", "산건물")
                + ","
                + juso(KEY_A, "9999999999", "경기도 가상군 가상면 66", "불일치")
                + "]");
    server
        .expect(requestTo(containsString("/addrLinkApi.do?confmKey=" + SEARCH_KEY + "&")))
        .andExpect(requestTo(containsString("keyword=%EA%B0%80%EC%83%81%EB%A1%9C%20912")))
        .andExpect(requestTo(containsString("resultType=json")))
        .andExpect(requestTo(containsString("countPerPage=10")))
        .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

    var result = client.search("가상로 912", () -> true);

    assertThat(result.outcome()).isEqualTo(BuildingUpstream.Outcome.OK);
    assertThat(result.value()).hasSize(2);
    assertThat(result.value().get(0).buildingKey()).isEqualTo(KEY_A);
    assertThat(result.value().get(0).roadAddress()).isEqualTo("경기도 가상군 가상로 912");
    assertThat(result.value().get(0).jibunAddress()).isEqualTo("경기도 가상군 가상면 66");
    assertThat(result.value().get(0).buildingName()).isEqualTo("가상빌딩");
    assertThat(result.value().get(1).buildingKey()).isEqualTo(KEY_B);
    assertThat(result.value().get(1).buildingName()).isNull();
    server.verify();
  }

  @Test
  void 결과가_없으면_없음이고_오류_코드나_JSON이_아닌_본문은_조회불가다() {
    var client = client();
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withSuccess(response("0", "0", "[]"), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withSuccess(response("E0001", "0", "null"), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withSuccess("<html></html>", MediaType.TEXT_HTML));
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("slow"));
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withException(new SocketTimeoutException("timed out " + SEARCH_KEY)));

    assertThat(client.search("가상로", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.EMPTY);
    assertThat(client.search("가상로", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    assertThat(client.search("가상로", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    assertThat(client.search("가상로", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.LIMITED);
    assertThat(client.search("가상로", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
  }

  @Test
  void 허가를_받지_못하면_호출하지_않는다() {
    var client = client();

    assertThat(client.search("가상로", () -> false).outcome())
        .isEqualTo(BuildingUpstream.Outcome.LIMITED);
    server.verify();
  }

  @Test
  void 성공_코드여도_결과_배열이_없거나_총건수와_맞지_않으면_없음이_아니라_조회불가다() {
    var client = client();
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withSuccess(response("0", "0", "null"), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(
            withSuccess(
                "{\"results\":{\"common\":{\"totalCount\":\"0\",\"errorCode\":\"0\"}}}",
                MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withSuccess(response("0", "3", "[]"), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withSuccess(response("0", "0", "\"\""), MediaType.APPLICATION_JSON));

    for (int i = 0; i < 4; i++) {
      assertThat(client.search("가상로", () -> true).outcome())
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 결과_배열에_항목이_있어도_모두_쓸_수_없으면_없음이_아니라_조회불가다() {
    var client = client();
    String body =
        response(
            "0",
            "2",
            "["
                + juso(KEY_MOUNTAIN, "4183031021", "경기도 가상군 가상면 산71-1", "산건물")
                + ","
                + juso(KEY_A, "9999999999", "경기도 가상군 가상면 66", "불일치")
                + "]");
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(withSuccess(response("0", "1", "[null]"), MediaType.APPLICATION_JSON));

    assertThat(client.search("가상로", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    assertThat(client.search("가상로", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
  }

  @Test
  void 총건수와_결과가_모순이거나_응답에_같은_키가_두_번_있으면_조회불가다() {
    var client = client();
    String one = juso(KEY_A, "4183031021", "경기도 가상군 가상면 66", "가상빌딩");
    String two = juso(KEY_B, "4183031021", "경기도 가상군 가상면 71-1", "");
    java.util.List<String> bodies =
        java.util.List.of(
            response("0", "0", "[" + one + "]"),
            response("0", "1", "[" + one + "," + two + "]"),
            response("0", "abc", "[" + one + "]"),
            "{\"results\":{\"common\":{\"errorCode\":\"0\"},\"juso\":[" + one + "]}}",
            "{\"results\":{\"common\":{\"totalCount\":\"1\",\"errorCode\":\"0\"},"
                + "\"juso\":["
                + one
                + "],\"juso\":[]}}");
    for (String body : bodies) {
      server.reset();
      server
          .expect(requestTo(containsString("/addrLinkApi.do")))
          .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
      assertThat(client.search("가상로", () -> true).outcome())
          .as(body)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 같은_건물관리번호에_지번_주소나_이름이_다른_행이_오면_행_순서와_무관하게_조회불가다() {
    var client = client();
    String lot66 = juso(KEY_A, "4183031021", "경기도 가상군 가상면 66", "가상빌딩");
    String lot661 = juso(KEY_A, "4183031021", "경기도 가상군 가상면 66-1", "가상빌딩");
    String otherName = juso(KEY_A, "4183031021", "경기도 가상군 가상면 66", "다른빌딩");
    java.util.List<String> bodies =
        java.util.List.of(
            response("0", "2", "[" + lot66 + "," + lot661 + "]"),
            response("0", "2", "[" + lot661 + "," + lot66 + "]"),
            response("0", "2", "[" + lot66 + "," + otherName + "]"),
            response("0", "2", "[" + otherName + "," + lot66 + "]"));
    for (String body : bodies) {
      server.reset();
      server
          .expect(requestTo(containsString("/addrLinkApi.do")))
          .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
      assertThat(client.search("가상로", () -> true).outcome())
          .as(body)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 지번_주소의_끝_번지가_건물관리번호의_필지와_다르거나_번지로_읽을_수_없으면_조회불가다() {
    var client = client();
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(
            withSuccess(
                response("0", "1", "[" + juso(KEY_B, "4183031021", "경기도 가상군 가상면 71", "가상빌딩") + "]"),
                MediaType.APPLICATION_JSON));
    assertThat(client.search("가상로", () -> true).outcome())
        .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);

    server.reset();
    server
        .expect(requestTo(containsString("/addrLinkApi.do")))
        .andRespond(
            withSuccess(
                response(
                    "0",
                    "2",
                    "["
                        + juso(KEY_B, "4183031021", "경기도 가상군 가상면 71-1번지", "가상빌딩")
                        + ","
                        + juso(KEY_A, "4183031021", "경기도 가상군 가상면 66 번지", "")
                        + "]"),
                MediaType.APPLICATION_JSON));
    var result = client.search("가상로", () -> true);
    assertThat(result.outcome()).isEqualTo(BuildingUpstream.Outcome.OK);
    assertThat(result.value()).hasSize(2);
  }

  @Test
  void 번지_접미_표기도_대조하고_읽을_수_없는_지번_표기는_통과시키지_않는다() {
    var client = client();
    for (String jibun :
        java.util.List.of(
            "경기도 가상군 가상면 71번지", "경기도 가상군 가상면 가상리", "경기도 가상군 가상면 71-1 가상빌딩", "경기도 가상군 가상면 71-1호")) {
      server.reset();
      server
          .expect(requestTo(containsString("/addrLinkApi.do")))
          .andRespond(
              withSuccess(
                  response("0", "1", "[" + juso(KEY_B, "4183031021", jibun, "가상빌딩") + "]"),
                  MediaType.APPLICATION_JSON));
      assertThat(client.search("가상로", () -> true).outcome())
          .as(jibun)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 지번_주소에_산_표기가_있으면_일반_필지_식별값과_같은_번지여도_조회불가다() {
    var client = client();
    for (String jibun :
        java.util.List.of("경기도 가상군 가상면 산 71-1", "경기도 가상군 가상면 산71-1", "경기도 가상군 산 가상면 71-1")) {
      server.reset();
      server
          .expect(requestTo(containsString("/addrLinkApi.do")))
          .andRespond(
              withSuccess(
                  response("0", "1", "[" + juso(KEY_B, "4183031021", jibun, "가상빌딩") + "]"),
                  MediaType.APPLICATION_JSON));
      assertThat(client.search("가상로", () -> true).outcome())
          .as(jibun)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }

  @Test
  void 관할코드는_건물관리번호의_앞_열_자리와_정확히_일치해야_한다() {
    var client = client();
    for (String adm : java.util.List.of("4", KEY_B.substring(0, 9), KEY_B.substring(0, 11))) {
      server.reset();
      server
          .expect(requestTo(containsString("/addrLinkApi.do")))
          .andRespond(
              withSuccess(
                  response("0", "1", "[" + juso(KEY_B, adm, "가상면 71-1", "가상빌딩") + "]"),
                  MediaType.APPLICATION_JSON));
      assertThat(client.search("가상로", () -> true).outcome())
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
    }
  }
}
