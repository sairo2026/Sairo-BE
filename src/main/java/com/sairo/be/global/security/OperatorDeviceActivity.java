package com.sairo.be.global.security;

import java.util.UUID;

public interface OperatorDeviceActivity {

  boolean recordActivity(UUID deviceId, long operatorId, String userAgent);
}
