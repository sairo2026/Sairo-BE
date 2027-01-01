package com.sairo.be.global.port.prod;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

final class DeliveryHttp {

  private DeliveryHttp() {}

  static int status(HttpClient client, HttpRequest request)
      throws IOException, InterruptedException {
    HttpResponse<InputStream> response =
        client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    try {
      response.body().close();
    } catch (IOException ignored) {
      return response.statusCode();
    }
    return response.statusCode();
  }
}
