package com.sairo.be.demo.service;

import java.util.List;

final class DemoCatalog {

  private DemoCatalog() {}

  enum Side {
    OWNER,
    BUYER,
    TENANT
  }

  record CustomerSpec(
      String key,
      String name,
      boolean corporation,
      String phone,
      DemoPersona manager,
      int ageDays,
      Side side,
      String memo) {}

  record DemandSpec(
      String customerKey,
      String dealType,
      String category,
      Long priceMin,
      Long priceMax,
      Long depositMin,
      Long depositMax,
      Long rentMin,
      Long rentMax,
      String region) {}

  record PropertySpec(
      String key,
      String category,
      String name,
      String address,
      String addressDetail,
      DemoPersona manager,
      double exclusiveArea,
      double supplyArea,
      String occupancy,
      String dealType,
      Long salePrice,
      Long deposit,
      Long rent,
      long maintenanceFee,
      String ownerKey,
      int ageDays,
      int photos,
      String description) {}

  record InterestSpec(String customerKey, String propertyKey, int ageDays, String note) {}

  record TaskSpec(
      DemoPersona assignee,
      String title,
      int dueOffset,
      String dueTime,
      String customerKey,
      String propertyKey,
      boolean done,
      String memo) {}

  private static final String GAON_ROAD = "가상시 시연구 가온로 11 (시연 가온마을 1단지)";
  private static final String NARAE_ROAD = "가상시 시연구 나래뜰길 25 (시연 나래뜰 아파트)";
  private static final String SAEBOM_ROAD = "가상시 시연구 새봄대로 108 (시연 새봄 오피스텔)";
  private static final String HARAM_ROAD = "가상시 시연구 하람로 7 (시연 하람빌라)";
  private static final String PLAZA_ROAD = "가상시 시연구 가온로 30 (시연 가온프라자 상가)";
  private static final String NARAESUP_ROAD = "가상시 시연구 나래숲로 3 (시연 나래숲 아파트)";
  private static final String BADA_ROAD = "가상시 시연구 바다길 12 (시연 바다 오피스텔)";

  static List<CustomerSpec> gaonCustomers() {
    return List.of(
        owner("C01", "시연 임대인 김가람", "1001", DemoPersona.OWNER, 112),
        owner("C02", "시연 임대인 이나린", "1002", DemoPersona.AGENT, 108),
        owner("C03", "시연 임대인 박도윤", "1003", DemoPersona.AGENT2, 104),
        owner("C04", "시연 임대인 최라온", "1004", DemoPersona.OWNER, 101),
        owner("C05", "시연 임대인 정마루", "1005", DemoPersona.AGENT, 97),
        owner("C06", "시연 임대인 윤바름", "1006", DemoPersona.AGENT2, 92),
        owner("C07", "시연 매도인 강다온", "1007", DemoPersona.OWNER, 85),
        owner("C08", "시연 매도인 조새솔", "1008", DemoPersona.AGENT, 78),
        owner("C09", "시연 임대인 한아름", "1009", DemoPersona.AGENT2, 71),
        owner("C10", "시연 임대인 오은별", "1010", DemoPersona.OWNER, 64),
        owner("C11", "시연 매도인 서하람", "1011", DemoPersona.AGENT, 58),
        owner("C12", "시연 임대인 신해솔", "1012", DemoPersona.AGENT2, 52),
        new CustomerSpec(
            "C13",
            "(주)시연가온상사",
            true,
            "010-0000-1013",
            DemoPersona.OWNER,
            47,
            Side.OWNER,
            "상가 2개 호실 보유 법인 고객"),
        owner("C14", "시연 매도인 문채원", "1014", DemoPersona.AGENT, 41),
        tenant("C15", "시연 임차인 하윤슬", "1015", DemoPersona.OWNER, 110),
        tenant("C16", "시연 임차인 권다인", "1016", DemoPersona.AGENT, 106),
        tenant("C17", "시연 임차인 송라희", "1017", DemoPersona.AGENT2, 102),
        tenant("C18", "시연 임차인 임세찬", "1018", DemoPersona.OWNER, 99),
        tenant("C19", "시연 임차인 배시우", "1019", DemoPersona.AGENT, 95),
        tenant("C20", "시연 임차인 황보람", "1020", DemoPersona.AGENT2, 90),
        buyer("C21", "시연 매수인 남궁별", "1021", DemoPersona.OWNER, 40),
        buyer("C22", "시연 매수인 류지안", "1022", DemoPersona.AGENT, 62),
        tenant("C23", "시연 임차인 전하린", "1023", DemoPersona.AGENT2, 50),
        tenant("C24", "시연 임차인 안소율", "1024", DemoPersona.OWNER, 21),
        buyer("C25", "시연 매수인 홍이준", "1025", DemoPersona.AGENT, 80),
        tenant("C26", "시연 임차인 유채아", "1026", DemoPersona.AGENT2, 35),
        buyer("C27", "시연 매수인 고은재", "1027", DemoPersona.AGENT, 9),
        tenant("C28", "시연 임차인 탁서진", "1028", DemoPersona.OWNER, 6),
        tenant("C29", "시연 임차인 명하준", "1029", DemoPersona.AGENT2, 12),
        tenant("C30", "시연 임차인 피예린", "1030", DemoPersona.OWNER, 4),
        buyer("C31", "시연 매수인 변도하", "1031", DemoPersona.AGENT, 15),
        buyer("C32", "시연 매수인 석지호", "1032", DemoPersona.OWNER, 18),
        tenant("C33", "시연 임차인 염다은", "1033", DemoPersona.AGENT2, 2),
        buyer("C34", "시연 매수인 국가윤", "1034", DemoPersona.AGENT, 25),
        buyer("C35", "시연 매수인 도은솔", "1035", DemoPersona.OWNER, 30),
        tenant("C36", "시연 임차인 마하늘", "1036", DemoPersona.AGENT, 14),
        tenant("C37", "시연 임차인 봉시아", "1037", DemoPersona.AGENT2, 20),
        buyer("C38", "시연 매수인 연우진", "1038", DemoPersona.OWNER, 45),
        tenant("C39", "시연 임차인 채이안", "1039", DemoPersona.AGENT2, 11),
        tenant("C40", "시연 임차인 하도겸", "1040", DemoPersona.AGENT, 1));
  }

  static List<CustomerSpec> naraeCustomers() {
    return List.of(
        owner("N1", "시연 임대인 백서윤", "2001", DemoPersona.PAID_OWNER, 130),
        owner("N2", "시연 매도인 남도현", "2002", DemoPersona.PAID_AGENT, 95),
        tenant("N3", "시연 임차인 차유나", "2003", DemoPersona.PAID_OWNER, 70),
        buyer("N4", "시연 매수인 진우빈", "2004", DemoPersona.PAID_AGENT, 10),
        tenant("N5", "시연 임차인 표하은", "2005", DemoPersona.PAID_OWNER, 16),
        buyer("N6", "시연 매수인 용시온", "2006", DemoPersona.PAID_AGENT, 28));
  }

  static List<DemandSpec> gaonDemands() {
    return List.of(
        lease("C15", "JEONSE", "APARTMENT", 400_000_000L, 470_000_000L),
        monthly("C16", "APARTMENT", 50_000_000L, 1_300_000L),
        lease("C17", "JEONSE", "APARTMENT", 450_000_000L, 500_000_000L),
        lease("C18", "JEONSE", "APARTMENT", 380_000_000L, 450_000_000L),
        monthly("C19", "APARTMENT", 80_000_000L, 1_200_000L),
        lease("C20", "JEONSE", "APARTMENT", 420_000_000L, 480_000_000L),
        sale("C21", "APARTMENT", 780_000_000L, 850_000_000L),
        sale("C22", "APARTMENT", 700_000_000L, 780_000_000L),
        monthly("C23", "OFFICETEL", 10_000_000L, 800_000L),
        lease("C24", "JEONSE", "OFFICETEL", 180_000_000L, 220_000_000L),
        sale("C25", "ROWHOUSE_MULTI", 280_000_000L, 330_000_000L),
        monthly("C26", "OFFICETEL", 20_000_000L, 900_000L),
        sale("C27", "APARTMENT", 800_000_000L, 900_000_000L),
        lease("C28", "JEONSE", "APARTMENT", 420_000_000L, 470_000_000L),
        lease("C29", "JEONSE", "APARTMENT", 400_000_000L, 480_000_000L),
        monthly("C30", "OFFICETEL", 10_000_000L, 750_000L),
        sale("C31", "APARTMENT", 750_000_000L, 820_000_000L),
        sale("C32", "APARTMENT", 820_000_000L, 900_000_000L),
        lease("C33", "JEONSE", "OFFICETEL", 180_000_000L, 210_000_000L),
        sale("C34", "APARTMENT", 780_000_000L, 870_000_000L),
        sale("C35", "RETAIL_OFFICE", 380_000_000L, 450_000_000L),
        monthly("C36", "ROWHOUSE_MULTI", 20_000_000L, 600_000L),
        lease("C37", "JEONSE", "OFFICETEL", 190_000_000L, 210_000_000L),
        sale("C38", "APARTMENT", 820_000_000L, 900_000_000L),
        monthly("C39", "OFFICETEL", 10_000_000L, 800_000L),
        lease("C40", "JEONSE", "ROWHOUSE_MULTI", 160_000_000L, 200_000_000L));
  }

  static List<DemandSpec> naraeDemands() {
    return List.of(
        lease("N3", "JEONSE", "APARTMENT", 350_000_000L, 400_000_000L),
        sale("N4", "APARTMENT", 650_000_000L, 720_000_000L),
        lease("N5", "JEONSE", "OFFICETEL", 170_000_000L, 200_000_000L),
        sale("N6", "OFFICETEL", 250_000_000L, 300_000_000L));
  }

  static List<PropertySpec> gaonProperties() {
    return List.of(
        apartment(
            "P01",
            GAON_ROAD,
            "시연 가온마을 1단지",
            "101동 1203호",
            DemoPersona.OWNER,
            "TENANT_OCCUPIED",
            "JEONSE",
            null,
            450_000_000L,
            null,
            "C01",
            110,
            0),
        apartment(
            "P02",
            GAON_ROAD,
            "시연 가온마을 1단지",
            "102동 504호",
            DemoPersona.AGENT,
            "TENANT_OCCUPIED",
            "MONTHLY",
            null,
            50_000_000L,
            1_200_000L,
            "C02",
            106,
            0),
        apartment(
            "P03",
            GAON_ROAD,
            "시연 가온마을 1단지",
            "103동 1801호",
            DemoPersona.AGENT2,
            "TENANT_OCCUPIED",
            "JEONSE",
            null,
            480_000_000L,
            null,
            "C03",
            102,
            0),
        apartment(
            "P04",
            NARAE_ROAD,
            "시연 나래뜰 아파트",
            "201동 902호",
            DemoPersona.OWNER,
            "TENANT_OCCUPIED",
            "JEONSE",
            null,
            420_000_000L,
            null,
            "C04",
            99,
            0),
        apartment(
            "P05",
            NARAE_ROAD,
            "시연 나래뜰 아파트",
            "202동 1105호",
            DemoPersona.AGENT,
            "TENANT_OCCUPIED",
            "MONTHLY",
            null,
            80_000_000L,
            1_150_000L,
            "C05",
            95,
            0),
        apartment(
            "P06",
            NARAE_ROAD,
            "시연 나래뜰 아파트",
            "203동 301호",
            DemoPersona.AGENT2,
            "TENANT_OCCUPIED",
            "JEONSE",
            null,
            440_000_000L,
            null,
            "C06",
            90,
            0),
        apartment(
            "P07",
            GAON_ROAD,
            "시연 가온마을 1단지",
            "104동 702호",
            DemoPersona.OWNER,
            "OWNER_OCCUPIED",
            "SALE",
            820_000_000L,
            null,
            null,
            "C07",
            70,
            0),
        apartment(
            "P08",
            NARAE_ROAD,
            "시연 나래뜰 아파트",
            "205동 1502호",
            DemoPersona.AGENT,
            "VACANT",
            "SALE",
            760_000_000L,
            null,
            null,
            "C08",
            75,
            0),
        officetel(
            "P09",
            "1201호",
            DemoPersona.AGENT2,
            "VACANT",
            "MONTHLY",
            null,
            10_000_000L,
            750_000L,
            "C09",
            68,
            0),
        officetel(
            "P10",
            "905호",
            DemoPersona.OWNER,
            "VACANT",
            "JEONSE",
            null,
            210_000_000L,
            null,
            "C10",
            60,
            0),
        new PropertySpec(
            "P11",
            "ROWHOUSE_MULTI",
            "시연 하람빌라 B동 201호",
            HARAM_ROAD,
            "B동 201호",
            DemoPersona.AGENT,
            59.4,
            72.1,
            "VACANT",
            "SALE",
            310_000_000L,
            null,
            null,
            90_000,
            "C11",
            88,
            0,
            "역세권 도보 8분, 남향 2층 세대"),
        officetel(
            "P12",
            "1507호",
            DemoPersona.AGENT2,
            "TENANT_OCCUPIED",
            "MONTHLY",
            null,
            20_000_000L,
            850_000L,
            "C12",
            50,
            0),
        apartment(
            "P13",
            GAON_ROAD,
            "시연 가온마을 1단지",
            "105동 1102호",
            DemoPersona.OWNER,
            "OWNER_OCCUPIED",
            "SALE",
            850_000_000L,
            null,
            null,
            "C07",
            40,
            2),
        apartment(
            "P14",
            GAON_ROAD,
            "시연 가온마을 1단지",
            "106동 803호",
            DemoPersona.AGENT,
            "VACANT",
            "JEONSE",
            null,
            460_000_000L,
            null,
            "C01",
            33,
            2),
        apartment(
            "P15",
            NARAE_ROAD,
            "시연 나래뜰 아파트",
            "207동 1201호",
            DemoPersona.AGENT2,
            "OWNER_OCCUPIED",
            "SALE",
            790_000_000L,
            null,
            null,
            "C08",
            29,
            2),
        apartment(
            "P16",
            NARAE_ROAD,
            "시연 나래뜰 아파트",
            "208동 604호",
            DemoPersona.AGENT,
            "VACANT",
            "MONTHLY",
            null,
            80_000_000L,
            1_100_000L,
            "C02",
            26,
            0),
        officetel(
            "P17",
            "702호",
            DemoPersona.OWNER,
            "VACANT",
            "MONTHLY",
            null,
            10_000_000L,
            700_000L,
            "C09",
            22,
            2),
        officetel(
            "P18",
            "1103호",
            DemoPersona.AGENT2,
            "VACANT",
            "JEONSE",
            null,
            200_000_000L,
            null,
            "C10",
            19,
            0),
        new PropertySpec(
            "P19",
            "ROWHOUSE_MULTI",
            "시연 하람빌라 A동 302호",
            HARAM_ROAD,
            "A동 302호",
            DemoPersona.AGENT,
            52.8,
            66.0,
            "VACANT",
            "JEONSE",
            null,
            180_000_000L,
            null,
            70_000,
            "C14",
            16,
            0,
            "리모델링 완료, 주차 1대 가능"),
        new PropertySpec(
            "P20",
            "ROWHOUSE_MULTI",
            "시연 하람빌라 C동 101호",
            HARAM_ROAD,
            "C동 101호",
            DemoPersona.AGENT2,
            46.2,
            58.3,
            "VACANT",
            "MONTHLY",
            null,
            20_000_000L,
            550_000L,
            60_000,
            "C12",
            13,
            0,
            "1층 세대, 개별 창고 있음"),
        new PropertySpec(
            "P21",
            "RETAIL_OFFICE",
            "시연 가온프라자 상가 103호",
            PLAZA_ROAD,
            "103호",
            DemoPersona.OWNER,
            66.0,
            99.0,
            "VACANT",
            "MONTHLY",
            null,
            30_000_000L,
            2_200_000L,
            250_000,
            "C13",
            37,
            0,
            "1층 코너 상가, 유동 인구 많음"),
        new PropertySpec(
            "P22",
            "RETAIL_OFFICE",
            "시연 가온프라자 상가 205호",
            PLAZA_ROAD,
            "205호",
            DemoPersona.AGENT,
            82.5,
            120.0,
            "VACANT",
            "SALE",
            420_000_000L,
            null,
            null,
            300_000,
            "C13",
            31,
            0,
            "2층 사무실 용도, 엘리베이터 인접"),
        apartment(
            "P23",
            GAON_ROAD,
            "시연 가온마을 1단지",
            "107동 1405호",
            DemoPersona.AGENT2,
            "OWNER_OCCUPIED",
            "SALE",
            880_000_000L,
            null,
            null,
            "C14",
            10,
            0),
        apartment(
            "P24",
            NARAE_ROAD,
            "시연 나래뜰 아파트",
            "209동 1003호",
            DemoPersona.OWNER,
            "VACANT",
            "JEONSE",
            null,
            430_000_000L,
            null,
            "C04",
            7,
            0));
  }

  static List<PropertySpec> naraeProperties() {
    return List.of(
        new PropertySpec(
            "NP1",
            "APARTMENT",
            "시연 나래숲 아파트 301동 1001호",
            NARAESUP_ROAD,
            "301동 1001호",
            DemoPersona.PAID_OWNER,
            84.9,
            112.4,
            "TENANT_OCCUPIED",
            "JEONSE",
            null,
            390_000_000L,
            null,
            220_000,
            "N1",
            125,
            0,
            "남향 판상형, 초등학교 도보 5분"),
        new PropertySpec(
            "NP2",
            "APARTMENT",
            "시연 나래숲 아파트 302동 702호",
            NARAESUP_ROAD,
            "302동 702호",
            DemoPersona.PAID_AGENT,
            59.9,
            79.3,
            "VACANT",
            "MONTHLY",
            null,
            30_000_000L,
            900_000L,
            160_000,
            "N1",
            60,
            2,
            "올수리 완료, 즉시 입주 가능"),
        new PropertySpec(
            "NP3",
            "OFFICETEL",
            "시연 바다 오피스텔 1402호",
            BADA_ROAD,
            "1402호",
            DemoPersona.PAID_AGENT,
            33.1,
            58.7,
            "VACANT",
            "SALE",
            280_000_000L,
            null,
            null,
            110_000,
            "N2",
            90,
            0,
            "역 직결 오피스텔, 바다 조망"),
        new PropertySpec(
            "NP4",
            "OFFICETEL",
            "시연 바다 오피스텔 808호",
            BADA_ROAD,
            "808호",
            DemoPersona.PAID_OWNER,
            29.8,
            52.0,
            "VACANT",
            "JEONSE",
            null,
            190_000_000L,
            null,
            100_000,
            "N2",
            40,
            0,
            "풀옵션, 관리비 저렴"),
        new PropertySpec(
            "NP5",
            "APARTMENT",
            "시연 나래숲 아파트 303동 1203호",
            NARAESUP_ROAD,
            "303동 1203호",
            DemoPersona.PAID_OWNER,
            101.2,
            132.0,
            "OWNER_OCCUPIED",
            "SALE",
            690_000_000L,
            null,
            null,
            260_000,
            "N1",
            20,
            0,
            "고층 남동향, 확장형"));
  }

  static List<InterestSpec> gaonInterests() {
    return List.of(
        new InterestSpec("C27", "P13", 8, "학군 때문에 105동 선호"),
        new InterestSpec("C27", "P23", 7, null),
        new InterestSpec("C28", "P14", 5, "전세 대출 가능 여부 확인 필요"),
        new InterestSpec("C29", "P24", 10, null),
        new InterestSpec("C31", "P15", 12, "고층 선호"),
        new InterestSpec("C32", "P23", 16, null),
        new InterestSpec("C34", "P13", 20, "주말 방문 희망"),
        new InterestSpec("C35", "P21", 28, "카페 창업 예정"),
        new InterestSpec("C33", "P17", 1, null),
        new InterestSpec("C38", "P15", 40, null));
  }

  static List<InterestSpec> naraeInterests() {
    return List.of(
        new InterestSpec("N4", "NP5", 9, "고층 선호"), new InterestSpec("N5", "NP4", 14, null));
  }

  static List<TaskSpec> gaonTasks() {
    return List.of(
        new TaskSpec(
            DemoPersona.OWNER, "재계약 의사 확인 전화", 0, "10:30", "C01", "P01", false, "만기 30일 전 안내"),
        new TaskSpec(
            DemoPersona.AGENT, "105동 1102호 사진 추가 촬영", 0, "15:00", null, "P13", false, null),
        new TaskSpec(DemoPersona.AGENT2, "잔금 대출 서류 확인", 0, null, "C24", "P10", false, null),
        new TaskSpec(
            DemoPersona.ASSISTANT, "방문 안내 문자 초안 준비", 0, "09:30", null, null, false, "오늘 오후 방문 2건"),
        new TaskSpec(DemoPersona.OWNER, "관리비 정산 내역 요청", -1, null, "C06", "P06", false, null),
        new TaskSpec(DemoPersona.AGENT, "상가 임대 조건 협의", 1, "11:00", "C13", "P21", false, null),
        new TaskSpec(DemoPersona.AGENT2, "신규 매물 현장 확인", 2, "14:00", "C14", "P23", false, null),
        new TaskSpec(DemoPersona.OWNER, "월말 결산 자료 검토", 4, null, null, null, false, null),
        new TaskSpec(DemoPersona.ASSISTANT, "매물 안내문 출력", 1, null, null, "P17", false, null),
        new TaskSpec(DemoPersona.AGENT, "등기부등본 열람", -3, null, "C22", "P08", true, null));
  }

  static List<TaskSpec> naraeTasks() {
    return List.of(
        new TaskSpec(DemoPersona.PAID_OWNER, "전세 만기 안내 준비", 0, "11:00", "N1", "NP1", false, null),
        new TaskSpec(DemoPersona.PAID_AGENT, "오피스텔 매수 상담 회신", 1, null, "N4", null, false, null),
        new TaskSpec(DemoPersona.PAID_AGENT, "매물 사진 정리", -1, null, null, "NP2", true, null));
  }

  private static CustomerSpec owner(
      String key, String name, String suffix, DemoPersona manager, int age) {
    return new CustomerSpec(key, name, false, "010-0000-" + suffix, manager, age, Side.OWNER, null);
  }

  private static CustomerSpec tenant(
      String key, String name, String suffix, DemoPersona manager, int age) {
    return new CustomerSpec(
        key, name, false, "010-0000-" + suffix, manager, age, Side.TENANT, null);
  }

  private static CustomerSpec buyer(
      String key, String name, String suffix, DemoPersona manager, int age) {
    return new CustomerSpec(key, name, false, "010-0000-" + suffix, manager, age, Side.BUYER, null);
  }

  private static DemandSpec lease(
      String key, String deal, String category, long depositMin, long depositMax) {
    return new DemandSpec(
        key, deal, category, null, null, depositMin, depositMax, null, null, "가상시 시연구");
  }

  private static DemandSpec monthly(String key, String category, long depositMax, long rentMax) {
    return new DemandSpec(
        key, "MONTHLY", category, null, null, null, depositMax, null, rentMax, "가상시 시연구");
  }

  private static DemandSpec sale(String key, String category, long priceMin, long priceMax) {
    return new DemandSpec(
        key, "SALE", category, priceMin, priceMax, null, null, null, null, "가상시 시연구");
  }

  private static PropertySpec apartment(
      String key,
      String road,
      String complex,
      String unit,
      DemoPersona manager,
      String occupancy,
      String deal,
      Long sale,
      Long deposit,
      Long rent,
      String owner,
      int age,
      int photos) {
    boolean large = unit.contains("12") || unit.contains("14") || unit.contains("18");
    return new PropertySpec(
        key,
        "APARTMENT",
        complex + " " + unit,
        road,
        unit,
        manager,
        large ? 84.97 : 59.92,
        large ? 112.4 : 82.6,
        occupancy,
        deal,
        sale,
        deposit,
        rent,
        large ? 250_000 : 180_000,
        owner,
        age,
        photos,
        large ? "남향 4베이, 단지 내 커뮤니티 이용 가능" : "역까지 도보 10분, 채광 좋음");
  }

  private static PropertySpec officetel(
      String key,
      String unit,
      DemoPersona manager,
      String occupancy,
      String deal,
      Long sale,
      Long deposit,
      Long rent,
      String owner,
      int age,
      int photos) {
    return new PropertySpec(
        key,
        "OFFICETEL",
        "시연 새봄 오피스텔 " + unit,
        SAEBOM_ROAD,
        unit,
        manager,
        28.6,
        49.5,
        occupancy,
        deal,
        sale,
        deposit,
        rent,
        120_000,
        owner,
        age,
        photos,
        "풀옵션 원룸형, 역 출구 바로 앞");
  }
}
