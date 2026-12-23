package com.rsargsyan.grabberr.main_ctx.adapters.driven.torbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxClient;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

// https://api-docs.torbox.app - every response is {success, error, detail, data}.
// Errors carry only the HTTP status or exception class, never a message: requestdl has the API
// key in its URL.
@Component
public class HttpTorboxClient implements TorboxClient {

  @Value("${grabberr.torbox.api-base-url:https://api.torbox.app/v1/api}")
  private String baseUrl;

  @Value("${grabberr.torbox.api-key:}")
  private String apiKey;

  private RestClient restClient;

  @PostConstruct
  public void init() {
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout(Duration.ofSeconds(10));
    factory.setReadTimeout(Duration.ofSeconds(30));
    restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
  }

  @Override
  public Optional<List<TorboxFile>> cachedFiles(String infoHash) {
    JsonNode data = call(() -> restClient.get()
        .uri(b -> b.path("/torrents/checkcached").queryParam("hash", infoHash)
            .queryParam("format", "object").queryParam("list_files", true).build())
        .header("Authorization", "Bearer " + apiKey)
        .retrieve().body(JsonNode.class)).path("data");
    JsonNode entry = data.path(infoHash.toLowerCase());
    if (entry.isMissingNode() || entry.isNull()) {
      // the hash key's case isn't documented
      var it = data.fields();
      if (it.hasNext()) entry = it.next().getValue();
    }
    if (entry.isMissingNode() || entry.isNull()) return Optional.empty();
    return Optional.of(files(entry.path("files")));
  }

  @Override
  public long addCached(String magnet) {
    LinkedMultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
    form.add("magnet", magnet);
    form.add("add_only_if_cached", "true");
    JsonNode data = call(() -> restClient.post().uri("/torrents/createtorrent")
        .header("Authorization", "Bearer " + apiKey)
        .contentType(MediaType.MULTIPART_FORM_DATA)
        .body(form)
        .retrieve().body(JsonNode.class)).path("data");
    if (!data.hasNonNull("torrent_id")) throw new TorboxException("no torrent id returned");
    return data.get("torrent_id").asLong();
  }

  @Override
  public List<TorboxFile> torrentFiles(long torrentId) {
    JsonNode data = call(() -> restClient.get()
        .uri(b -> b.path("/torrents/myitem").queryParam("id", torrentId).queryParam("bypass_cache", true).build())
        .header("Authorization", "Bearer " + apiKey)
        .retrieve().body(JsonNode.class)).path("data");
    return files(data.path("files"));
  }

  @Override
  public String downloadLink(long torrentId, long fileId) {
    JsonNode data = call(() -> restClient.get()
        .uri(b -> b.path("/torrents/requestdl").queryParam("token", apiKey)
            .queryParam("torrent_id", torrentId).queryParam("file_id", fileId).build())
        .retrieve().body(JsonNode.class)).path("data");
    if (!data.isTextual() || data.asText().isBlank()) throw new TorboxException("no download link returned");
    return data.asText();
  }

  @Override
  public void delete(long torrentId) {
    call(() -> restClient.post().uri("/torrents/controltorrent")
        .header("Authorization", "Bearer " + apiKey)
        .contentType(MediaType.APPLICATION_JSON)
        .body(Map.of("torrent_id", torrentId, "operation", "delete"))
        .retrieve().body(JsonNode.class));
  }

  private static List<TorboxFile> files(JsonNode files) {
    List<TorboxFile> result = new ArrayList<>();
    for (JsonNode f : files) {
      result.add(new TorboxFile(f.path("id").asLong(), f.path("name").asText(""), f.path("size").asLong(0)));
    }
    return result;
  }

  private static JsonNode call(Supplier<JsonNode> request) {
    try {
      JsonNode body = request.get();
      return body != null ? body : NullNode.getInstance();
    } catch (HttpStatusCodeException e) {
      throw new TorboxException("HTTP " + e.getStatusCode().value()
          + (e.getResponseBodyAsString().contains("DOWNLOAD_NOT_CACHED") ? " (not cached)" : ""));
    } catch (RuntimeException e) {
      throw new TorboxException(e.getClass().getSimpleName());
    }
  }
}
