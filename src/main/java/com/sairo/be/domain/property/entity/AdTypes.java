package com.sairo.be.domain.property.entity;

public final class AdTypes {

  private AdTypes() {}

  public enum AdFormat {
    FIELDS,
    LONG_TEXT,
    SHORT_TEXT
  }

  public enum AdKind {
    LAND,
    DETACHED_HOUSE,
    MULTI_HOUSE,
    OTHER_BUILDING;

    public boolean building() {
      return this != LAND;
    }

    public boolean house() {
      return this == DETACHED_HOUSE || this == MULTI_HOUSE;
    }
  }

  public enum AdRegistryNote {
    NONE,
    UNREGISTERED,
    VIOLATION
  }

  public enum AdFloorBand {
    LOW("저층"),
    MID("중층"),
    HIGH("고층");

    public final String label;

    AdFloorBand(String label) {
      this.label = label;
    }
  }

  public enum AdApprovalKind {
    USE_APPROVAL("사용승인일"),
    USE_INSPECTION("사용검사일"),
    COMPLETION("준공인가일");

    public final String label;

    AdApprovalKind(String label) {
      this.label = label;
    }
  }

  public enum AdDirection {
    EAST("동향"),
    WEST("서향"),
    SOUTH("남향"),
    NORTH("북향"),
    NORTH_EAST("북동향"),
    SOUTH_EAST("남동향"),
    SOUTH_WEST("남서향"),
    NORTH_WEST("북서향");

    public final String label;

    AdDirection(String label) {
      this.label = label;
    }
  }

  public enum AdDirectionBasis {
    LIVING_ROOM("거실"),
    MAIN_BEDROOM("안방"),
    MAIN_ENTRANCE("주된 출입구");

    public final String label;

    AdDirectionBasis(String label) {
      this.label = label;
    }
  }

  public enum AdMaintenanceType {
    NONE,
    FIXED,
    VARIABLE
  }

  public enum AdMaintenanceItem {
    COMMON("일반(공용)관리비"),
    ELECTRICITY("전기료"),
    WATER("수도료"),
    GAS("가스사용료"),
    HEATING("난방비"),
    INTERNET("인터넷 사용료"),
    TV("TV 사용료"),
    OTHER("기타관리비");

    public final String label;

    AdMaintenanceItem(String label) {
      this.label = label;
    }
  }

  public enum AdState {
    READY,
    POSTED,
    WITHDRAWN,
    CANCELLED;

    public boolean open() {
      return this == READY || this == POSTED;
    }
  }

  public enum AdAttention {
    NONE,
    FIX,
    TAKE_DOWN
  }

  public enum AdWithdrawReason {
    DEAL_COMPLETED,
    CLIENT_REQUEST,
    CHANNEL_EXPIRED,
    PROPERTY_CLOSED,
    OTHER
  }

  public enum AdEventAction {
    CONFIRMED,
    RECONFIRMED,
    EXPORTED,
    POSTED,
    WITHDRAWN,
    CANCELLED,
    AUTO_CANCELLED,
    NEEDS_FIX,
    NEEDS_TAKE_DOWN,
    RESOLVED
  }
}
