package com.sairo.be.global.port.prod;

import com.sairo.be.global.port.AttachmentScanner;

public final class ScannerFixtures {

  private ScannerFixtures() {}

  public static AttachmentScanner clamAv(int port) {
    return new ClamAvAttachmentScanner("127.0.0.1", port);
  }
}
