package com.rsargsyan.grabberr.main_ctx.core.app;

import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.CachedFile;
import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.Torrent;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.FileDownloadStatus;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.TorrentFile;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.TorrentStatus;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxClient;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxClient.TorboxFile;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxStateStore;
import com.rsargsyan.grabberr.main_ctx.core.ports.repository.CachedFileRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Best-effort shortcut for large files: if TorBox has the torrent cached, ffprobe reads the file
 * through a TorBox link (only its first few MB, so egress stays small) and the metadata is stored
 * on the file while qBittorrent is still downloading it. Callers can then judge the file without
 * waiting for the download, and unclaim it to stop it. The qBittorrent download is never changed:
 * whatever goes wrong here, the file simply gets its metadata the usual way once downloaded.
 *
 * Off when no API key is set. Every TorBox call is counted against per-minute limits kept in
 * Redis; if they're reached, or Redis is down, the file is skipped this time.
 */
@Slf4j
@Service
public class TorboxMetadataService {

  private static final List<FileDownloadStatus> STATUSES =
      List.of(FileDownloadStatus.SUBMITTED, FileDownloadStatus.DOWNLOADING);

  @Value("${grabberr.torbox.api-key:}")
  private String apiKey;

  @Value("${grabberr.torbox.min-file-size-bytes:26843545600}")
  private long minFileSizeBytes;

  @Value("${grabberr.torbox.not-cached-ttl:PT6H}")
  private Duration notCachedTtl;

  @Value("${grabberr.torbox.retry-delay:PT30M}")
  private Duration retryDelay;

  @Value("${grabberr.torbox.ffprobe-timeout:PT60S}")
  private Duration ffprobeTimeout;

  private final CachedFileRepository cachedFileRepository;
  private final TorboxClient torbox;
  private final TorboxStateStore store;
  private final TransactionTemplate tx;

  public TorboxMetadataService(CachedFileRepository cachedFileRepository, TorboxClient torbox,
                               TorboxStateStore store, TransactionTemplate tx) {
    this.cachedFileRepository = cachedFileRepository;
    this.torbox = torbox;
    this.store = store;
    this.tx = tx;
  }

  public boolean isEnabled() {
    return apiKey != null && !apiKey.isBlank();
  }

  public void poll() {
    if (!isEnabled()) return;
    for (Long id : cachedFileRepository.findIdsWithoutMetadataByStatusIn(STATUSES)) {
      try {
        probe(id);
      } catch (Exception e) {
        log.warn("TorBox metadata for cachedFile [{}] failed, retrying in {}: {}", id, retryDelay, e.getMessage());
        store.mark(retryKey(id), retryDelay);
      }
    }
  }

  private record Candidate(String infoHash, String magnet, TorrentFile file) {}

  private void probe(Long id) throws Exception {
    if (store.isMarked(retryKey(id))) return;
    Candidate c = tx.execute(s -> candidate(id));
    if (c == null || store.isMarked(notCachedKey(c.infoHash()))) return;

    if (!store.tryAcquire(1, 0)) {
      log.debug("TorBox rate limit reached, skipping cachedFile [{}] for now", id);
      return;
    }
    Optional<List<TorboxFile>> cached = torbox.cachedFiles(c.infoHash());
    if (cached.isEmpty()) {
      log.info("Torrent [{}] isn't cached on TorBox", c.infoHash());
      store.mark(notCachedKey(c.infoHash()), notCachedTtl);
      return;
    }
    if (match(cached.get(), c.file()).isEmpty()) {
      log.info("CachedFile [{}]: no matching file in TorBox's cached torrent [{}]", id, c.infoHash());
      store.mark(retryKey(id), notCachedTtl);
      return;
    }

    // createtorrent + myitem + requestdl + the clean-up delete, one of them a requestdl call
    if (!store.tryAcquire(4, 1)) {
      log.debug("TorBox rate limit reached, skipping cachedFile [{}] for now", id);
      return;
    }
    long torrentId = torbox.addCached(c.magnet());
    try {
      TorboxFile accountFile = match(torbox.torrentFiles(torrentId), c.file())
          .orElseThrow(() -> new TorboxClient.TorboxException("file not found in the account's torrent"));
      String metadata = ffprobe(torbox.downloadLink(torrentId, accountFile.id()));
      if (metadata == null) throw new TorboxClient.TorboxException("ffprobe couldn't read the file");
      boolean saved = save(id, metadata);
      log.info("CachedFile [{}]: metadata read through TorBox{}", id, saved ? "" : ", but the file moved on: not saved");
    } finally {
      try {
        torbox.delete(torrentId);
      } catch (Exception e) {
        log.warn("Couldn't remove torrent {} from the TorBox account: {}", torrentId, e.getMessage());
      }
    }
  }

  private Candidate candidate(Long id) {
    CachedFile cf = cachedFileRepository.findById(id).orElse(null);
    if (cf == null || cf.getMetadata() != null || !STATUSES.contains(cf.getStatus())) return null;
    Torrent torrent = cf.getTorrent();
    if (torrent.getStatus() != TorrentStatus.READY) return null;
    TorrentFile file = torrent.getFiles().stream()
        .filter(f -> f.index() == cf.getFileIndex()).findFirst().orElse(null);
    if (file == null || file.sizeBytes() <= minFileSizeBytes) return null;
    String url = torrent.getDownloadUrl();
    String magnet = url != null && url.startsWith("magnet:") ? url : "magnet:?xt=urn:btih:" + torrent.getInfoHash();
    return new Candidate(torrent.getInfoHash(), magnet, file);
  }

  /** Stores the metadata unless the file got it some other way or moved on meanwhile. */
  private boolean save(Long id, String metadata) {
    for (int attempt = 0; ; attempt++) {
      try {
        return Boolean.TRUE.equals(tx.execute(s -> {
          CachedFile cf = cachedFileRepository.findById(id).orElse(null);
          if (cf == null || cf.getMetadata() != null || !STATUSES.contains(cf.getStatus())) return false;
          cf.setEarlyMetadata(metadata);
          cachedFileRepository.save(cf);
          return true;
        }));
      } catch (ObjectOptimisticLockingFailureException e) {
        if (attempt >= 2) throw e; // the download poll saved the file meanwhile: read it again
      }
    }
  }

  /** The unique file with the same size, or, among several, the one with the same file name. */
  static Optional<TorboxFile> match(List<TorboxFile> files, TorrentFile file) {
    List<TorboxFile> sameSize = files.stream().filter(f -> f.size() == file.sizeBytes()).toList();
    if (sameSize.size() == 1) return Optional.of(sameSize.get(0));
    List<TorboxFile> sameName = sameSize.stream()
        .filter(f -> baseName(f.name()).equalsIgnoreCase(baseName(file.name()))).toList();
    return sameName.size() == 1 ? Optional.of(sameName.get(0)) : Optional.empty();
  }

  private static String baseName(String path) {
    if (path == null) return "";
    return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
  }

  /**
   * Same output as the post-download ffprobe, with a time limit. Neither the URL nor ffprobe's
   * messages are logged: the link gives access to the file.
   */
  private String ffprobe(String url) throws Exception {
    Process process = new ProcessBuilder(
        "ffprobe", "-v", "error", "-rw_timeout", String.valueOf(Duration.ofSeconds(30).toNanos() / 1000),
        "-print_format", "json", "-show_format", "-show_streams", url)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start();
    CompletableFuture<byte[]> output = CompletableFuture.supplyAsync(() -> {
      try {
        return process.getInputStream().readAllBytes();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    });
    if (!process.waitFor(ffprobeTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
      process.destroyForcibly();
      log.warn("ffprobe through TorBox took longer than {}, stopped", ffprobeTimeout);
      return null;
    }
    if (process.exitValue() != 0) {
      log.warn("ffprobe through TorBox exited with code {}", process.exitValue());
      return null;
    }
    return new String(output.get(10, TimeUnit.SECONDS));
  }

  private static String retryKey(Long cachedFileId) {
    return "skip-file:" + cachedFileId;
  }

  private static String notCachedKey(String infoHash) {
    return "not-cached:" + infoHash.toLowerCase();
  }
}
