package com.sairo.be.domain.migration.service;

public final class GoogleDriveClients {

  private GoogleDriveClients() {}

  public static GoogleDriveClient at(String url) {
    return new GoogleDriveClient(url, url);
  }
}
