package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.customer.service.SensitiveDataDetector;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ImportSensitiveColumns {

  private static final Pattern HEADER_SUFFIX = Pattern.compile("\\s*\\(\\d+\\)\\s*$");
  private static final Pattern OPTIONAL_SUFFIX =
      Pattern.compile("\\s*[(（](?:필수|선택|옵션|optional|required)[)）]\\s*$");
  private static final Pattern DIGIT_COMMA = Pattern.compile("(?<=\\d),(?=\\d{3})");
  private static final Pattern LINE_BREAK = Pattern.compile("\\R");
  private static final Pattern NUMBER_PUNCTUATION = Pattern.compile("[0-9+() ./-]+");

  private static final Pattern SENSITIVE_HEADER =
      Pattern.compile(
          "주민등록(?!\\s*(?:상\\s*)?(?:성명|이름|명의|주소|현주소|거주지|소재지|주거지|지(?![가-힣])))|주민\\s*번호|외국인등록(?!\\s*증?\\s*(?:상\\s*)?(?:성명|이름|명의|주소|현주소|거주지|소재지|주거지))|외국인번호|(?<![a-z0-9])pw(?![a-z0-9])|암호\\s*(?:번호)?\\s*$|(?<![a-z0-9])pin(?![a-z0-9])|핀\\s*번호|여권\\s*(?:번호|no|id|#)|여권\\s*$|passport\\s*(?:no|number|num|id|#)|passport\\s*$|카드\\s*번호|cvc|cvv|비밀\\s*번호|비번|(?:도어락|현관|출입)\\s*번호(?!\\s*키)|패스워드|password|passwd|otp|계좌\\s*번호|(?:입금|환불|출금|가상)\\s*계좌(?:\\s*(?:번호|no|number))?\\s*(?:[(（\\[]\\s*(?:필수|선택|번호|입력|원본)?\\s*[)）\\]])?\\s*$|account\\s*(?:no|number)|resident\\s*(?:registration|reg|id|number|no)|ssn",
          Pattern.CASE_INSENSITIVE);

  private static final List<String> AMOUNT_TOKENS =
      List.of(
          "가격", "거래가", "실거래", "낙찰", "감정가", "공시가", "분양", "프리미엄", "희망", "호가", "금액", "보증", "월세", "전세",
          "매매", "권리", "채권", "최고액", "근저당", "설정액", "관리비", "융자", "대출", "시세", "수수료", "잔금", "계약금", "중도금",
          "임대료", "만원", "price", "amount", "deposit", "rent");

  private static final Pattern AMOUNT_TOKEN = Pattern.compile("^(?:[0-9][0-9,.]*[억천만원]*|[억천만원]+)$");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private static final Pattern GROUPED_DIGITS =
      Pattern.compile(
          "(?<!\\d)(?:\\d{4}(?:[.\\s]\\d{4}){2,3}|\\d{4}[.\\s]\\d{6}[.\\s]\\d{5})(?!\\d)");
  private static final Pattern THOUSANDS_GROUPED = Pattern.compile("^\\d{1,3}(?:[.,\\s]\\d{3})+$");
  private static final Pattern SECRET_WORD =
      Pattern.compile(
          "(?:비밀\\s*번호|비번|암호(?!화폐)|passport(?:\\s*(?:number|no\\.?|#|id))?|여권\\s*(?:번호|no|id)|(?<![A-Za-z])pw(?![A-Za-z])|(?:도어락|현관|출입구?|공동현관|대문|게이트|gate|인터폰|intercom|키패드|keypad|lock\\s*box|자동문|키박스|열쇠)\\s*(?:번호|코드|비번)|패스워드|password|passwd|cvc|cvv)[은는이가]?(?:\\s*[:=：]\\s*(?!(?:없음|없습니다|해당\\s*없음|미설정|미정|모름|공란|n/?a|none|null|-)(?:\\s*[(（][^)）]*[)）])?\\s*(?:\\R|$))\\S|\\s*\\d{3,}|\\s+[A-Za-z0-9!@#$%^&*]{4,})",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern LABELED_SECRET =
      Pattern.compile(
          "(?:비밀\\s*번호|비번|(?<![A-Za-z])pw(?![A-Za-z])|패스워드|password|passwd|otp|cvc|cvv|(?<![A-Za-z])pin(?![A-Za-z])|암호(?!화폐)|door\\s*code|access\\s*code|entry\\s*code|pass\\s*code|passcode|key\\s*box|여권|카드\\s*[은는이가]?\\s*(?:번호|코드|비번)|계좌|주민\\s*(?:등록)?|(?:공동\\s*)?현관|도어락|출입(?:문|구)?|키\\s*박스|열쇠)\\s*[은는이가]?\\s*(?:번호|코드|비번)?\\s*[:=：]?\\s*(?:(?:[가-힣]{1,8}|[A-Za-z]{1,2})\\s+){0,2}(?!\\d{4}[-./]\\d{1,2}[-./]\\d{1,2})(?![A-Za-z]{2,5}-[A-Za-z]*\\d)(?<!(?:CR|LR|SR)\\s{0,1})(?!(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])(?![0-9A-Za-z])(?!\\s*(?:을|를)?\\s*(?:누르|눌|입력|치세|치면|입니다)))(?=[0-9A-Za-z*#!@-]*\\d)[0-9A-Za-z*#!@-]{3,}+(?![동호층개대평명천만억원년월]|\\s[동호층개대평명천만억원년월](?![가-힣])|번지|호실|개월|,\\d{3})",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern TRAILING_PAREN =
      Pattern.compile("^(.*?)(\\s*[(（][^)）]*[)）])$", Pattern.DOTALL);
  private static final Pattern NONE_VALUE =
      Pattern.compile(
          "^(?:없음|없습니다|해당\\s*없음|미설정|미정|모름|공란|n/?a|none|null|-)(?:\\s*[(（](?![^)）]*(?:\\d{4}|\\d[\\d\\s-]{5,}))[^)）]*[)）])?$",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern NON_PORTAL_HEADER = Pattern.compile("계좌|카드|주민|외국인|여권|비밀|비번|사업자");
  private static final Pattern DOOR_LABELED =
      Pattern.compile(
          "(?:gate|door|access|entry|lock\\s*box|keypad|intercom)\\s*(?:code|pin)\\s*(?:[:=：]|\\bis\\b)?\\s*(?=[0-9A-Za-z*#-]*\\d)[0-9A-Za-z*#-]{3,12}(?![0-9A-Za-z])",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern DOOR_SENTENCE =
      Pattern.compile(
          "(?:공동\\s*현관|현관|대문|게이트|gate|인터폰|도어락|출입(?:문|구)?|키\\s*박스|열쇠)[^\\n0-9]{0,20}?(?<![0-9A-Za-z])(?<![A-Za-z]{1,3}\\s?)(?!(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])(?![0-9A-Za-z])(?!\\s*(?:을|를)?\\s*(?:누르|눌|입력|치세|치면|입니다)))[0-9*#]{4,8}(?![0-9A-Za-z]|[가-힣](?<!번)|번[가-힣](?<![을를이은는])|[-./:]\\d|\\s*(?:동|호|층|번지|호실|개|명|대|평|원|년|월|일)(?![가-힣]))",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern PORTAL_ID_HEADER =
      Pattern.compile(
          "(?:매물|물건|광고|접수|관리|등록|계약|고객|문서|거래|주문)\\s*(?:번호|no|id)", Pattern.CASE_INSENSITIVE);
  private static final Pattern INTL_PHONE =
      Pattern.compile("^\\+\\d{1,3}[\\s-]?\\(?0?\\)?\\d{1,3}[\\s-]?\\d{3,4}[\\s-]?\\d{4}$");
  private static final Pattern BANK_ACCOUNT =
      Pattern.compile(
          "(?:은행|뱅크|통장|입금|계좌(?:\\s*번호)?|농협|우체국|새마을금고|신협|수협|산림조합|국민|신한|우리|하나|기업|제일|씨티|부산|대구|광주|전북|경남|제주|카카오|토스|케이|(?<![A-Za-z])(?:IBK|KB|NH|SC|BNK|DGB|JB|KDB)(?![A-Za-z]))\\s*(?:[(（][^)）]*[)）]|(?:[가-힣]{2,6}\\s+){1,2})?\\s*[:：]?\\s*\\d[\\d\\s-]{7,}\\d");
  private static final Pattern CARD_RUN =
      Pattern.compile("(?<!\\d)\\d(?:[\\s-]?\\d){12,18}(?!\\d)");
  private static final Pattern NON_ACCOUNT_NUMBER_HEADER =
      Pattern.compile("금액|한도|잔액|수수료|여부|유무|일자|날짜|일시|[일월년]\\s*$");
  private static final Pattern DOOR_CODE =
      Pattern.compile(
          "(?:공동\\s*현관|현관|대문|게이트|gate|인터폰|intercom|키패드|keypad|lock\\s*box|자동문|도어락|출입(?:문|구)?|키\\s*박스|열쇠)\\s*(?:번호|코드|비번|code|pin)?\\s*[은는이가]?\\s*[:=：]?\\s*(?!(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])(?![0-9A-Za-z])(?!\\s*(?:을|를)?\\s*(?:누르|눌|입력|치세|치면|입니다)))[0-9*#]{4,}(?![0-9A-Za-z가-힣]|[-./:]\\d|\\s*(?:동|호|층|번지|호실|개|명|대|평|원|년|월|일)(?![가-힣]))",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern ACCOUNT_HEADER =
      Pattern.compile("계좌|통장|account", Pattern.CASE_INSENSITIVE);
  private static final Pattern ACCOUNT_DIGITS = Pattern.compile("^\\d[\\d\\-\\s]{8,}\\d$");
  private static final Pattern STATUS_HEADER =
      Pattern.compile("(?:여부|유무|확인|변경|가능|필요|완료|상태|확인일|변경일|예정일|예정|일자|날짜|일시|[가-힣]일)\\s*$");
  private static final Pattern STATUS_VALUE =
      Pattern.compile(
          "^(?:[가-힣\\s,./~-]{1,30}(?:\\s*[(（](?:[가-힣\\s,./]|\\d{4}\\s*[-./]\\s*\\d{1,2}\\s*[-./]\\s*\\d{1,2}|\\d{1,2}\\s*:\\s*\\d{2}|\\d{1,2}\\s*[월일시분년]){1,30}[)）])?|[yYnNoOxX01]|yes|no|ok|-|\\d{4}\\s*년\\s*\\d{1,2}\\s*월\\s*\\d{1,2}\\s*일(?:\\s*[(（][월화수목금토일](?:요일)?[)）])?(?:\\s*(?:오전|오후)?\\s*\\d{1,2}\\s*(?::\\s*\\d{2}(?::\\d{2})?|시(?:\\s*\\d{1,2}\\s*분)?))?|(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])|\\d{4}\\s*[-./]\\s*\\d{1,2}\\s*[-./]\\s*\\d{1,2}\\.?(?:\\s*[(（][월화수목금토일](?:요일)?[)）])?(?:\\s*T?\\s*(?:오전|오후)?\\s*(?:\\d{1,2}:\\d{2}(?::\\d{2})?|\\d{1,2}\\s*시(?:\\s*\\d{1,2}\\s*분)?))?)(?:\\s*[(（][월화수목금토일](?:요일)?[)）])?$",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern NEUTRAL =
      Pattern.compile(
          "\\d[\\d,]*\\s*(?:만|천|억)?\\s*원|\\d{4}\\s*년\\s*\\d{1,2}\\s*월\\s*\\d{1,2}\\s*일");
  private static final Pattern BUSINESS_NUMBER = Pattern.compile("\\d{3}-\\d{2}-\\d{5}");
  private static final Pattern WHOLE_NUMBER_VALUE = Pattern.compile("^[0-9,.\\s~～원]+$");
  private static final Pattern BIG_NUMBER = Pattern.compile("(?<![\\d,.])\\d{10,13}(?![\\d,.])");
  private static final Pattern SECRET_CONTEXT_HEADER =
      Pattern.compile(
          "공동\\s*현관|현관|도어락|출입|키\\s*박스|열쇠|보안|잠금|비번|비밀|password|keybox|door\\s*(?:lock|code)|access\\s*code|entry\\s*code|lock\\s*code|pass\\s*code|passcode|security|자동문|대문|게이트|gate|인터폰|intercom|키패드|keypad|lock\\s*box",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern CODE_RUN =
      Pattern.compile(
          "(?<![0-9A-Za-z])[0-9A-Za-z!@#$%^&*]{3,}(?![0-9A-Za-z가-힣])(?!\\s*(?:동|호|층|번지|호실|개|명|대|평|원|년|월|일)(?![가-힣]))");
  private static final Pattern NON_AMOUNT_HEADER = Pattern.compile("계좌|카드|번호|비번|비밀|코드|id");
  private static final Pattern DATE_BASED_ID =
      Pattern.compile("^(?:\\d{4}-\\d{2}-\\d{2}|\\d{8})(?:-\\d{1,6})?$");
  private static final Pattern TRAILING_NOTE = Pattern.compile("\\s*[(（][^)）]*[)）]\\s*$");
  private static final Pattern EXTENSION_TOKEN =
      Pattern.compile(
          "(?:내선|extension|ext\\.?|tel\\.?|전화|연락처)\\s*(?:번호)?\\s*[:：]?\\s*\\d{2,6}(?!\\d)",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern PHONE_TOKEN =
      Pattern.compile(
          "(?<![0-9])(?:\\d{2,4}-\\d{3,4}-\\d{4}|1[5-9]\\d{2}-\\d{4}|0\\d{1,2}-\\d{3,4}-\\d{4})(?![0-9])");
  private static final Pattern MODEL_TOKEN =
      Pattern.compile(
          "(?<![0-9A-Za-z])[A-Za-z]{2,5}-[A-Za-z]{1,3}\\d{2,5}[A-Za-z]?(?![0-9A-Za-z])");
  private static final Pattern SECRET_WORD_HEADER =
      Pattern.compile("비밀|비번|암호|password|passcode|pin|코드|code", Pattern.CASE_INSENSITIVE);
  private static final Pattern LETTER_WORDS =
      Pattern.compile("^[A-Za-z]{4,20}(?:\\s+[A-Za-z]{2,20})*$");
  private static final Pattern PASSPORT_LABELED =
      Pattern.compile(
          "(?:여권|passport)[^\\n]{0,12}?(?<![A-Za-z0-9])[A-Za-z]{1,2}\\d{7,8}(?!\\d)",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern MODEL_HEADER =
      Pattern.compile("모델|model|브랜드|brand|제조사|종류|유형|방식|업체|규격|배터리|사양|제품|수량|개수|색상|전원");
  private static final Pattern NOT_CODE_HEADER =
      Pattern.compile(
          "(?:위치|장소|설치|설명|안내|방법|절차|방식|규칙|전달|공유|문구|location|place|position|instruction|instructions|how)\\s*$");
  private static final Pattern POSITION_CODE =
      Pattern.compile(
          "(?:코드|번호|비번|암호)\\s*[:=：]?\\s*[0-9A-Za-z*#]{3,10}(?![0-9A-Za-z가-힣])|(?<![0-9A-Za-z\\-./:])[0-9*#]{4,}(?=\\s*번(?![지길호째]))|(?<![0-9A-Za-z\\-./:])[0-9*#]{4,}(?![0-9A-Za-z가-힣]|[-./:]\\d|\\s*(?:동|호|층|번지|호실|개|명|대|평|원|년|월|일)(?![가-힣]))|\\((?=[^)]*\\d)(?![A-Za-z]\\d{1,3}\\))[0-9A-Za-z*#]{3,10}\\)"
              + "|(?<![0-9A-Za-z\\-./:])(?=[0-9A-Za-z]*[A-Za-z])(?=[0-9A-Za-z]*\\d)(?![A-Za-z]\\d{1,3}(?![0-9A-Za-z])|\\d{1,3}[A-Za-z](?![0-9A-Za-z]))[0-9A-Za-z]{3,10}(?![0-9A-Za-z가-힣])");
  private static final Pattern GUIDE_HEADER =
      Pattern.compile(
          "(?:전달|안내|공유|확인)\\s*(?:방법|방식|절차|규칙)\\s*$|(?:방법|방식|절차|규칙|설명|안내|전달|공유|문구)\\s*$");
  private static final Pattern PHONE_FORM =
      Pattern.compile("^(?:0\\d{1,3}|\\+82[-\\s]?\\d{1,2})[-\\s]?\\d{3,4}[-\\s]?\\d{4}$");
  private static final Pattern STRAY_NUMBER = Pattern.compile("^\\d[\\d\\-\\s]{8,}\\d$");
  private static final Pattern PREFIXED_ID =
      Pattern.compile("^[A-Za-z]{2,10}[-_](\\d{8,16})(?:[-_]\\d{1,6})?$");
  private static final Pattern SEPARATED_DIGITS = Pattern.compile("^\\d[\\d\\s-]*\\d$");
  private static final Pattern DIGIT_SEPARATOR = Pattern.compile("[\\s-]");
  private static final Pattern CONTAINS_WHITESPACE = Pattern.compile(".*\\s.*");
  private static final Pattern CARD_DIGITS = Pattern.compile("^\\d{13,19}$");
  private static final Pattern LONG_DIGIT_RUN = Pattern.compile("\\d{10,}");
  private static final Pattern PURE_GROUPS = Pattern.compile("^\\d[\\d.\\s-]*\\d$");
  private static final Pattern SEPARATOR = Pattern.compile("[.\\s]");

  private ImportSensitiveColumns() {}

  public static boolean isPlainAmount(String value) {
    if (value == null) {
      return false;
    }
    String text = value.strip();
    if (text.isEmpty()) {
      return false;
    }
    for (String token : WHITESPACE.split(text)) {
      if (!AMOUNT_TOKEN.matcher(token).matches()) {
        return false;
      }
    }
    if (THOUSANDS_GROUPED.matcher(text).matches()) {
      return true;
    }
    if (LONG_DIGIT_RUN.matcher(text).find()) {
      return false;
    }
    String compact = text.replaceAll("[\\s.]", "");
    return !(compact.chars().allMatch(Character::isDigit) && compact.length() >= 10);
  }

  public static boolean holdsCardNumber(String text) {
    if (!hasDigits(text, 13)) {
      return false;
    }
    String cleaned = text.indexOf(',') < 0 ? text : DIGIT_COMMA.matcher(text).replaceAll("");
    Matcher matcher = CARD_RUN.matcher(cleaned);
    while (matcher.find()) {
      String digits = DIGIT_SEPARATOR.matcher(matcher.group()).replaceAll("");
      if (digits.length() >= 13 && passesLuhn(digits)) {
        return true;
      }
    }
    return false;
  }

  private static boolean holdsBankAccount(String text) {
    Matcher matcher = BANK_ACCOUNT.matcher(text);
    while (matcher.find()) {
      String digits = matcher.group().replaceAll("^[^0-9]+", "").strip();
      String rest = text.substring(matcher.end());
      boolean generic = matcher.group().matches("^(?:통장|입금).*");
      if (rest.matches("(?s)^\\s*(?:원|만원|억|천).*")
          || (generic && digits.indexOf(' ') < 0 && digits.indexOf('-') < 0)) {
        continue;
      }
      if (!PHONE_FORM.matcher(digits).matches()
          && !digits.matches("^(?:19|20)\\d{2}\\s*[-./]\\s*\\d{1,2}\\s*[-./]\\s*\\d{1,2}(?!\\d).*")
          && digits.replaceAll("\\D", "").length() >= 9) {
        return true;
      }
    }
    return false;
  }

  public static boolean holdsLabeledSecret(String text) {
    // 이 분기는 모두 문자로 된 표지가 필요하다. 카드·계좌·주민번호 자체 검사는 별도다.
    return text != null
        && (holdsSecretLabel(text) || hasDigits(text, 9))
        && labeledSecretMatches(text);
  }

  static boolean labeledSecretMatches(String text) {
    return !NUMBER_PUNCTUATION.matcher(text).matches()
        && (SECRET_WORD.matcher(text).find()
            || DOOR_CODE.matcher(text).find()
            || LABELED_SECRET.matcher(text).find()
            || DOOR_SENTENCE.matcher(text).find()
            || DOOR_LABELED.matcher(text).find()
            || PASSPORT_LABELED.matcher(text).find()
            || holdsBankAccount(text));
  }

  // 표지 패턴이 찾는 낱말마다 반드시 이어지는 두 글자다. 하나도 없으면 은행 계좌 표지만 남는다.
  static boolean holdsSecretLabel(String text) {
    for (int i = 1; i < text.length(); i++) {
      char next = lower(text.charAt(i));
      boolean label =
          switch (lower(text.charAt(i - 1))) {
            case '비' -> next == '밀' || next == '번';
            case '암' -> next == '호';
            case '여' -> next == '권';
            case '도' -> next == '어';
            case '현' -> next == '관';
            case '출' -> next == '입';
            case '대' -> next == '문';
            case '게' -> next == '이';
            case '인' -> next == '터';
            case '키' -> next == '패';
            case '자' -> next == '동';
            case '박' -> next == '스';
            case '열' -> next == '쇠';
            case '패' -> next == '스';
            case '카' -> next == '드';
            case '계' -> next == '좌';
            case '주' -> next == '민';
            case 'p' -> next == 'a' || next == 'w' || next == 'i';
            case 'c' -> next == 'v' || next == 'c' || next == 'k';
            case 'g' -> next == 'a';
            case 'r' -> next == 'c' || next == 'y';
            case 'k' -> next == 'e';
            case 't' -> next == 'p';
            case 'o' -> next == 'o';
            default -> false;
          };
      if (label) {
        return true;
      }
    }
    return false;
  }

  private static char lower(char value) {
    return value >= 'A' && value <= 'Z' ? (char) (value + 32) : value;
  }

  public static boolean looksSensitiveText(String field, String text) {
    if (holdsCardNumber(text) || holdsLabeledSecret(text)) {
      return true;
    }
    if (!hasDigits(text, 10) && !text.contains(": ")) {
      return false;
    }
    String cleaned = SensitiveDataDetector.withoutLabeledBusinessNumbers(text);
    for (String line : LINE_BREAK.split(cleaned)) {
      int cut = line.indexOf(": ");
      boolean sensitive =
          cut > 0
              ? labeledLineSensitive(line.substring(0, cut), line.substring(cut + 2))
              : looksSensitive(field, line);
      if (sensitive) {
        return true;
      }
    }
    return false;
  }

  private static boolean labeledLineSensitive(String label, String value) {
    if (value.isBlank() || NONE_VALUE.matcher(value.strip()).matches()) {
      return false;
    }
    return isSensitiveHeader(label)
        || (value.contains(": ") && looksSensitiveText(label, value))
        || statusHoldsValue(label, value)
        || looksLikeIdentityNumber(value)
        || looksSensitive(label, groupAmount(label, value));
  }

  public static boolean statusHoldsValue(String column, String value) {
    return statusHoldsValue(column, value, null);
  }

  static boolean statusHoldsValue(String column, String value, PreviewHeaders headers) {
    return column != null
            && value != null
            && !value.isBlank()
            && (headers == null ? isSensitiveStatus(column) : headers.sensitiveStatus(column))
            && !STATUS_VALUE.matcher(value.strip()).matches()
        || secretContextHoldsCode(column, value, headers);
  }

  private static boolean isSensitiveStatus(String column) {
    return SENSITIVE_HEADER.matcher(column).find() && STATUS_HEADER.matcher(core(column)).find();
  }

  private static String core(String column) {
    String text = column.strip();
    String previous;
    do {
      previous = text;
      text = TRAILING_NOTE.matcher(text).replaceFirst("");
    } while (!text.equals(previous));
    return text;
  }

  // 미리보기 한 번의 매핑 열에만 사용한다. 셀 값이나 값에 따라 달라지는 판정은 저장하지 않는다.
  static final class PreviewHeaders {
    private final Map<String, Boolean> sensitive = new HashMap<>();
    private final Map<String, Boolean> amount = new HashMap<>();
    private final Map<String, Boolean> sensitiveStatus = new HashMap<>();
    private final Map<String, Boolean> secretContext = new HashMap<>();
    private final Map<String, Boolean> account = new HashMap<>();

    private boolean sensitive(String column) {
      return sensitive.computeIfAbsent(column, ImportSensitiveColumns::isSensitiveHeader);
    }

    private boolean amount(String column) {
      return amount.computeIfAbsent(column, ImportSensitiveColumns::isAmountLike);
    }

    private boolean sensitiveStatus(String column) {
      return sensitiveStatus.computeIfAbsent(column, ImportSensitiveColumns::isSensitiveStatus);
    }

    private boolean secretContext(String column) {
      return secretContext.computeIfAbsent(column, ImportSensitiveColumns::isSecretContext);
    }

    private boolean account(String column) {
      return account.computeIfAbsent(column, ImportSensitiveColumns::isAccountNumberHeader);
    }
  }

  public static boolean headerHoldsCode(String column, String value) {
    return headerHoldsCode(column, value, null);
  }

  static boolean headerHoldsCode(String column, String value, PreviewHeaders headers) {
    return secretContextHoldsCode(column, value, headers)
        || accountColumnHoldsNumber(column, value, headers)
        || (column != null
            && value != null
            && (headers == null ? isSensitiveHeader(column) : headers.sensitive(column))
            && !value.isBlank());
  }

  private static boolean isSecretContext(String column) {
    return SECRET_CONTEXT_HEADER.matcher(column).find();
  }

  private static boolean secretContextHoldsCode(
      String column, String value, PreviewHeaders headers) {
    if (column == null
        || value == null
        || !(headers == null ? isSecretContext(column) : headers.secretContext(column))) {
      return false;
    }
    if (MODEL_HEADER.matcher(core(column)).find() && !SECRET_WORD_HEADER.matcher(column).find()) {
      return false;
    }
    if (NOT_CODE_HEADER.matcher(core(column)).find()) {
      String withoutPhones =
          PHONE_TOKEN.matcher(EXTENSION_TOKEN.matcher(value).replaceAll(" ")).replaceAll(" ");
      return POSITION_CODE.matcher(withoutPhones).find();
    }
    if (value.matches("(?s).*[가-힣].*") && !value.matches("(?s).*[0-9!@#$%^&*].*")) {
      return false;
    }
    if (LETTER_WORDS.matcher(value.strip()).matches()
        && !SECRET_WORD_HEADER.matcher(column).find()) {
      return false;
    }
    String withoutModels = MODEL_TOKEN.matcher(value).replaceAll(" ");
    return CODE_RUN.matcher(withoutModels).find()
        && !(STATUS_HEADER.matcher(core(column)).find()
            && STATUS_VALUE.matcher(value.strip()).matches());
  }

  private static boolean passesLuhn(String digits) {
    int sum = 0;
    boolean doubled = false;
    for (int index = digits.length() - 1; index >= 0; index--) {
      int digit = digits.charAt(index) - '0';
      if (doubled) {
        digit *= 2;
        if (digit > 9) {
          digit -= 9;
        }
      }
      sum += digit;
      doubled = !doubled;
    }
    return sum % 10 == 0;
  }

  public static final String MERGED_COLUMNS = "(여러 열)";

  public static boolean isMergedColumn(String column) {
    return MERGED_COLUMNS.equals(column);
  }

  static boolean cellHoldsSecret(String field, String grouped, String raw) {
    // 표지 없는 한 줄은 mergedTextHoldsSecret에서도 열 이름 없이 같은 값을 검사한다.
    // 열 이름은 looksSensitive에서 예외만 추가하므로 두 검사 중 더 엄격한 결과를 한 번 구한다.
    if (raw.equals(grouped)
        && raw.equals(raw.strip())
        && raw.indexOf('\n') < 0
        && !raw.contains(": ")) {
      return looksSensitiveText(null, raw);
    }
    return looksSensitiveText(field, grouped) || mergedTextHoldsSecret(raw);
  }

  public static boolean mergedTextHoldsSecret(String text) {
    if (text == null || text.isBlank()) {
      return false;
    }
    String label = null;
    for (String line : text.split("\n")) {
      int split = line.indexOf(": ");
      String value;
      if (split > 0 && !line.startsWith(" ") && !line.startsWith("\t")) {
        label = line.substring(0, split);
        value = line.substring(split + 2);
      } else if (label != null) {
        value = line.strip();
      } else {
        if (looksSensitiveText(null, line.strip())) {
          return true;
        }
        continue;
      }
      if (NONE_VALUE.matcher(value.strip()).matches()) {
        if (isSensitiveHeader(label)) {
          label = null;
        }
        continue;
      }
      if (headerHoldsCode(label, value)
          || accountColumnHoldsNumber(label, value)
          || statusHoldsValue(label, value)
          || looksSensitiveText(label, groupAmount(label, value))) {
        return true;
      }
    }
    return false;
  }

  public static boolean blocksExtra(String column, String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    String text = value.replace("\r\n", "\n").replace('\r', '\n');
    return isSensitiveHeader(column)
        || accountColumnHoldsNumber(column, text)
        || statusHoldsValue(column, text)
        || looksLikeIdentityNumber(text)
        || looksSensitiveText(column, groupAmount(column, text));
  }

  public static boolean looksLikeSecretFor(String field, String header, String value) {
    return looksLikeSecretFor(field, header, value, null);
  }

  static boolean looksLikeSecretFor(
      String field, String header, String value, PreviewHeaders headers) {
    return looksLikeSecretFor(field, value) || headerHoldsCode(header, value, headers);
  }

  public static boolean looksLikeSecretFor(String field, String value) {
    if (value != null && prefixedBusinessId(value.strip())) {
      return false;
    }
    // holdsLabeledSecret은 looksLikeSecret의 표지 패턴도 모두 검사한다.
    if (looksLikeIdentityNumber(value)
        || (value != null && holdsCardNumber(value))
        || holdsLabeledSecret(value)) {
      return true;
    }
    if (value == null || !hasDigits(value, 10) || DATE_BASED_ID.matcher(value.strip()).matches()) {
      return false;
    }
    if (CARD_DIGITS.matcher(value.strip()).matches() && passesLuhn(value.strip())) {
      return true;
    }
    if (SEPARATED_DIGITS.matcher(value.strip()).matches()) {
      String digits = DIGIT_SEPARATOR.matcher(value).replaceAll("");
      if (CARD_DIGITS.matcher(digits).matches() && passesLuhn(digits)) {
        return true;
      }
    }
    boolean separated = value.indexOf('-') >= 0 || CONTAINS_WHITESPACE.matcher(value).matches();
    return separated
        && (!ImportTargetFields.MAINTENANCE_FEE_AMOUNT.equals(field)
            || (holdsStrayNumber(value) && !THOUSANDS_GROUPED.matcher(value.strip()).matches()))
        && looksSensitive(null, value);
  }

  public static boolean isPrefixedBusinessId(String value) {
    return value != null && prefixedBusinessId(value.strip());
  }

  public static boolean holdsStrayNumber(String value) {
    if (value == null) {
      return false;
    }
    String stripped = value.strip();
    if (stripped.indexOf('-') < 0 && stripped.indexOf(' ') < 0) {
      return false;
    }
    if (!STRAY_NUMBER.matcher(stripped).matches()
        || stripped.replaceAll("\\D", "").length() < 10
        || stripped.matches("^\\d{3}-\\d{2}-\\d{5}$")
        || DATE_BASED_ID.matcher(stripped).matches()
        || PHONE_FORM.matcher(stripped).matches()) {
      return false;
    }
    return true;
  }

  private static boolean prefixedBusinessId(String value) {
    if (!hasDigits(value, 8)) {
      return false;
    }
    Matcher matcher = PREFIXED_ID.matcher(value);
    if (!matcher.matches()) {
      return false;
    }
    String digits = matcher.group(1);
    if (digits.length() == 8) {
      return digits.matches("(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])");
    }
    if (digits.length() != 13) {
      return false;
    }
    int month = Integer.parseInt(digits.substring(2, 4));
    int day = Integer.parseInt(digits.substring(4, 6));
    int sex = digits.charAt(6) - '0';
    return !(month >= 1 && month <= 12 && day >= 1 && day <= 31 && sex >= 1 && sex <= 8);
  }

  public static boolean accountColumnHoldsNumber(String column, String value) {
    return accountColumnHoldsNumber(column, value, null);
  }

  private static boolean isAccountNumberHeader(String column) {
    return ACCOUNT_HEADER.matcher(column).find()
        && !NON_ACCOUNT_NUMBER_HEADER.matcher(core(column)).find();
  }

  private static boolean accountColumnHoldsNumber(
      String column, String value, PreviewHeaders headers) {
    return column != null
        && value != null
        && (headers == null ? isAccountNumberHeader(column) : headers.account(column))
        && !DATE_BASED_ID.matcher(value.strip()).matches()
        && (ACCOUNT_DIGITS.matcher(value.strip()).matches()
            || (value.replaceAll("\\D", "").length() >= 9 && !value.contains("원")));
  }

  public static boolean looksLikeSecret(String value) {
    return looksLikeIdentityNumber(value)
        || (value != null
            && (SECRET_WORD.matcher(value).find()
                || DOOR_CODE.matcher(value).find()
                || LABELED_SECRET.matcher(value).find()));
  }

  public static String groupAmount(String column, String value) {
    return groupAmount(column, value, null);
  }

  static String groupAmount(String column, String value, PreviewHeaders headers) {
    if (value == null || !(headers == null ? isAmountLike(column) : headers.amount(column))) {
      return value;
    }
    Matcher noted = TRAILING_PAREN.matcher(value);
    if (noted.matches() && !noted.group(1).isBlank()) {
      String head = groupAmount(column, noted.group(1), headers);
      return head.equals(noted.group(1)) ? value : head + noted.group(2);
    }
    if (!WHOLE_NUMBER_VALUE.matcher(value.strip()).matches()) {
      String[] parts = value.split("\\s*[~～/]\\s*", -1);
      if (parts.length < 2) {
        return value;
      }
      for (String part : parts) {
        if (!WHOLE_NUMBER_VALUE.matcher(part.strip()).matches()) {
          return value;
        }
      }
    }
    Matcher matcher = BIG_NUMBER.matcher(value);
    StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      String digits = matcher.group();
      String grouped = String.format(Locale.ROOT, "%,d", Long.parseLong(digits));
      matcher.appendReplacement(out, Matcher.quoteReplacement(grouped));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  public static boolean looksLikeIdentityNumber(String value) {
    return value != null
        && hasDigits(value, 13)
        && (SensitiveDataDetector.detectIdentityNumber(value)
            || (value.indexOf('.') >= 0
                && SensitiveDataDetector.detectIdentityNumber(value.replace('.', '-'))));
  }

  // SensitiveDataDetector의 숫자 판정은 계좌 10자리, 주민번호 13자리부터다.
  // 아래 치환은 숫자를 늘리지 않는다. 짧은 비밀 값과 표지 검사는 이 조건을 적용하지 않는다.
  private static boolean hasDigits(String value, int required) {
    if (value.length() < required) {
      return false;
    }
    int digits = 0;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c >= '0' && c <= '9' && ++digits == required) {
        return true;
      }
    }
    return false;
  }

  public static boolean looksSensitive(String column, String value) {
    if (value == null || !hasDigits(value, 10) || SensitiveDataDetector.isDomesticPhone(value)) {
      return false;
    }
    if (looksLikeIdentityNumber(value)) {
      return true;
    }
    if (isAmountLike(column) && isPlainAmount(value)) {
      return false;
    }
    if (DATE_BASED_ID.matcher(value.strip()).matches()) {
      return false;
    }
    if (INTL_PHONE.matcher(value.strip()).matches()) {
      return false;
    }
    if (column != null
        && PORTAL_ID_HEADER.matcher(column).find()
        && !NON_PORTAL_HEADER.matcher(column).find()
        && value.strip().matches("^\\d{10,12}$")) {
      return false;
    }
    if (column != null
        && column.contains("사업자")
        && BUSINESS_NUMBER.matcher(value.strip()).matches()) {
      return false;
    }
    if (isAmountLike(column) && isAmountRange(value)) {
      return false;
    }
    if (SensitiveDataDetector.detect(NEUTRAL.matcher(value).replaceAll("금액"))) {
      return true;
    }
    String stripped = value.strip();
    // 점·공백이 없으면 숫자 묶음도 없고, 숫자와 하이픈만 있는 값은 이미 그대로 검사했다.
    if (stripped.equals(value) && !SEPARATOR.matcher(value).find()) {
      return false;
    }
    if (PURE_GROUPS.matcher(stripped).matches()
        && SensitiveDataDetector.detect(SEPARATOR.matcher(stripped).replaceAll("-"))) {
      return true;
    }
    Matcher matcher = GROUPED_DIGITS.matcher(value);
    while (matcher.find()) {
      if (SensitiveDataDetector.detect(SEPARATOR.matcher(matcher.group()).replaceAll("-"))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isAmountRange(String value) {
    String[] parts = value.split("[~～/]");
    if (parts.length < 2) {
      return false;
    }
    for (String part : parts) {
      String trimmed = part.strip();
      if (!isPlainAmount(trimmed) && !trimmed.matches("^\\d{10,13}$")) {
        return false;
      }
    }
    return true;
  }

  public static boolean isSensitiveHeader(String column) {
    if (column == null) {
      return false;
    }
    String name =
        OPTIONAL_SUFFIX.matcher(HEADER_SUFFIX.matcher(column).replaceFirst("")).replaceFirst("");
    if (STATUS_HEADER.matcher(core(name)).find() || GUIDE_HEADER.matcher(core(name)).find()) {
      return false;
    }
    String bare = TRAILING_NOTE.matcher(name).replaceFirst("");
    return SENSITIVE_HEADER.matcher(name).find()
        || (!ACCOUNT_HEADER.matcher(name).find() && SENSITIVE_HEADER.matcher(bare).find());
  }

  public static boolean isAmountLike(String column) {
    if (column == null) {
      return false;
    }
    String lower = column.toLowerCase(Locale.ROOT);
    if (NON_AMOUNT_HEADER.matcher(lower).find()
        && !(lower.matches(".*(?:금액|잔액|한도)\\s*$") && !lower.matches(".*(?:번호|비번|비밀|코드|id).*"))) {
      return false;
    }
    return AMOUNT_TOKENS.stream().anyMatch(lower::contains);
  }
}
