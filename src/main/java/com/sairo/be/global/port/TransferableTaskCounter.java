package com.sairo.be.global.port;

public interface TransferableTaskCounter {

  int CAP = 1000;

  int countTransferableTasks(long officeId, long membershipId, int limit);
}
