package com.sairo.be.domain.property.repository;

public final class UnitSpelling {

  private static final String START = "(^|[^0-9])0*";
  private static final String OTHER_UNIT =
      "(단지|차|평|평형|층|동|블록|블럭|세대|가구|관|개|년|월|일|만|억|㎡|[mM]2)([^0-9A-Za-z가-힣]|$)";
  private static final String END = "(?!\\s*([0-9]|" + OTHER_UNIT + "))(호|[\\s,()/-]|$)";

  private UnitSpelling() {}

  public static String pattern(String dong, String ho) {
    if (dong == null) {
      return START + ho + END;
    }
    String building = START + dong + "\\s*";
    return ho == null ? building + "(동|-)" : building + "(동(.*[^0-9])?|-\\s*)0*" + ho + END;
  }

  public static String matches(String column) {
    return "lower(" + column + ") ~ :unitPattern";
  }
}
