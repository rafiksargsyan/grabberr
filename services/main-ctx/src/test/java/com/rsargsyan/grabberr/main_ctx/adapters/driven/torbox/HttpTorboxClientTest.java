package com.rsargsyan.grabberr.main_ctx.adapters.driven.torbox;

import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Against an in-process fake TorBox that answers like the real API. */
class HttpTorboxClientTest {

  static HttpServer server;
  static final List<String> requests = new CopyOnWriteArrayList<>();
  HttpTorboxClient client;

  @BeforeAll
  static void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    server.createContext("/", ex -> {
      String body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
      String path = ex.getRequestURI().getPath();
      String query = ex.getRequestURI().getRawQuery();
      requests.add(ex.getRequestMethod() + " " + path + "?" + query + " auth=" + ex.getRequestHeaders().getFirst("Authorization") + " body=" + body);
      String resp;
      int code = 200;
      if (path.endsWith("/torrents/checkcached")) {
        resp = query.contains("hash=cached")
            ? "{\"success\":true,\"data\":{\"cached\":{\"name\":\"M\",\"size\":30,\"files\":[{\"id\":0,\"name\":\"M/m.mkv\",\"size\":30}]}}}"
            : "{\"success\":true,\"data\":{}}";
      } else if (path.endsWith("/torrents/createtorrent")) {
        if (body.contains("uncached")) { code = 404; resp = "{\"success\":false,\"error\":\"DOWNLOAD_NOT_CACHED\"}"; }
        else resp = "{\"success\":true,\"data\":{\"torrent_id\":77}}";
      } else if (path.endsWith("/torrents/myitem")) {
        resp = "{\"success\":true,\"data\":{\"id\":77,\"files\":[{\"id\":5,\"name\":\"M/m.mkv\",\"size\":30}]}}";
      } else if (path.endsWith("/torrents/requestdl")) {
        resp = "{\"success\":true,\"data\":\"https://cdn.example/dl/77/5\"}";
      } else if (path.endsWith("/torrents/controltorrent")) {
        resp = "{\"success\":true,\"data\":null}";
      } else { code = 404; resp = "{}"; }
      byte[] out = resp.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(code, out.length);
      ex.getResponseBody().write(out);
      ex.close();
    });
    server.start();
  }

  @AfterAll
  static void stop() { server.stop(0); }

  @BeforeEach
  void setUp() {
    requests.clear();
    client = new HttpTorboxClient();
    ReflectionTestUtils.setField(client, "baseUrl", "http://localhost:" + server.getAddress().getPort() + "/v1/api");
    ReflectionTestUtils.setField(client, "apiKey", "KEY");
    client.init();
  }

  @Test
  void fullFlow() {
    assertThat(client.cachedFiles("cached")).contains(List.of(new TorboxClient.TorboxFile(0, "M/m.mkv", 30)));
    assertThat(client.cachedFiles("other")).isEmpty();
    assertThat(client.addCached("magnet:?xt=urn:btih:cached")).isEqualTo(77);
    assertThat(client.torrentFiles(77)).containsExactly(new TorboxClient.TorboxFile(5, "M/m.mkv", 30));
    assertThat(client.downloadLink(77, 5)).isEqualTo("https://cdn.example/dl/77/5");
    client.delete(77);

    assertThat(requests.get(0)).contains("format=object").contains("list_files=true").contains("auth=Bearer KEY");
    assertThat(requests.get(2)).contains("POST /v1/api/torrents/createtorrent").contains("add_only_if_cached").contains("true");
    assertThat(requests.get(3)).contains("id=77").contains("bypass_cache=true");
    assertThat(requests.get(4)).contains("token=KEY").contains("torrent_id=77").contains("file_id=5");
    assertThat(requests.get(5)).contains("POST /v1/api/torrents/controltorrent")
        .contains("\"torrent_id\":77").contains("\"operation\":\"delete\"");
  }

  @Test
  void errorsNeverCarryTheKey() {
    assertThatThrownBy(() -> client.addCached("magnet:?xt=urn:btih:uncached"))
        .isInstanceOf(TorboxClient.TorboxException.class)
        .hasMessage("HTTP 404 (not cached)");
    ReflectionTestUtils.setField(client, "baseUrl", "http://localhost:1/v1/api");
    client.init();
    assertThatThrownBy(() -> client.downloadLink(77, 5))
        .isInstanceOf(TorboxClient.TorboxException.class)
        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("KEY"));
  }

  private static byte[] readAll(InputStream in) throws java.io.IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    in.transferTo(out);
    return out.toByteArray();
  }
}
