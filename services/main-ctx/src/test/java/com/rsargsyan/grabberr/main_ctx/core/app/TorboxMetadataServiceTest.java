package com.rsargsyan.grabberr.main_ctx.core.app;

import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.CachedFile;
import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.Torrent;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.FileDownloadStatus;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.TorrentFile;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxClient;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxClient.TorboxFile;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxStateStore;
import com.rsargsyan.grabberr.main_ctx.core.ports.repository.CachedFileRepository;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TorboxMetadataServiceTest {

  static final long GB = 1024L * 1024 * 1024;
  static final long BIG = 30 * GB;

  @TempDir static Path tmp;
  static String sampleFile;

  CachedFileRepository repo;
  TorboxClient torbox;
  FakeStore store;
  TorboxMetadataService service;
  CachedFile cf;

  @BeforeAll
  static void makeSample() throws Exception {
    sampleFile = tmp.resolve("sample.mkv").toString();
    Process p;
    try {
      p = new ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=duration=2:size=320x240:rate=10",
          "-f", "lavfi", "-i", "sine=duration=2", "-metadata:s:a:0", "language=eng", "-shortest", sampleFile)
          .redirectErrorStream(true).start();
    } catch (Exception e) {
      assumeTrue(false, "ffmpeg not installed");
      return;
    }
    assumeTrue(p.waitFor() == 0, "ffmpeg couldn't make the sample");
  }

  @BeforeEach
  void setUp() {
    repo = mock(CachedFileRepository.class);
    torbox = mock(TorboxClient.class);
    store = new FakeStore();
    service = new TorboxMetadataService(repo, torbox, store, new TransactionTemplate(mock(PlatformTransactionManager.class)));
    ReflectionTestUtils.setField(service, "apiKey", "KEY");
    ReflectionTestUtils.setField(service, "minFileSizeBytes", 25 * GB);
    ReflectionTestUtils.setField(service, "notCachedTtl", Duration.ofHours(6));
    ReflectionTestUtils.setField(service, "retryDelay", Duration.ofMinutes(30));
    ReflectionTestUtils.setField(service, "ffprobeTimeout", Duration.ofSeconds(30));
    cf = file(BIG, "magnet:?xt=urn:btih:abc&dn=M");
    when(repo.findIdsWithoutMetadataByStatusIn(anyList())).thenReturn(List.of(1L));
    when(repo.findById(1L)).thenAnswer(i -> Optional.of(cf));
  }

  static CachedFile file(long size, String url) {
    Torrent t = new Torrent("abc", url);
    t.markReady(List.of(new TorrentFile(0, "M/sample.txt", 10), new TorrentFile(1, "M/m.mkv", size)));
    CachedFile f = new CachedFile(t, 1);
    f.markDownloading();
    return f;
  }

  void cachedOnTorbox() {
    when(torbox.cachedFiles("abc")).thenReturn(Optional.of(List.of(
        new TorboxFile(0, "M/sample.txt", 10), new TorboxFile(1, "M/m.mkv", BIG))));
    when(torbox.addCached(anyString())).thenReturn(77L);
    when(torbox.torrentFiles(77)).thenReturn(List.of(new TorboxFile(4, "M/sample.txt", 10), new TorboxFile(9, "M/m.mkv", BIG)));
    when(torbox.downloadLink(77, 9)).thenReturn(sampleFile);
  }

  @Test
  void cached_readsMetadataEarly_andRemovesTheTorrent() {
    cachedOnTorbox();
    service.poll();
    assertThat(cf.getMetadata()).contains("\"codec_type\": \"video\"").contains("\"codec_type\": \"audio\"");
    assertThat(cf.getStatus()).isEqualTo(FileDownloadStatus.DOWNLOADING);
    verify(torbox).addCached("magnet:?xt=urn:btih:abc&dn=M");
    verify(torbox).delete(77);
    assertThat(store.calls).isEqualTo(5);
    assertThat(store.linkCalls).isEqualTo(1);
  }

  @Test
  void httpSource_usesAHashMagnet() {
    cf = file(BIG, "http://jackett/dl?x=1");
    cachedOnTorbox();
    service.poll();
    verify(torbox).addCached("magnet:?xt=urn:btih:abc");
  }

  @Test
  void smallFile_isLeftAlone() {
    cf = file(20 * GB, "magnet:?xt=urn:btih:abc");
    service.poll();
    verifyNoInteractions(torbox);
    assertThat(cf.getMetadata()).isNull();
  }

  @Test
  void disabledWithoutKey() {
    ReflectionTestUtils.setField(service, "apiKey", "");
    service.poll();
    verifyNoInteractions(torbox, repo);
  }

  @Test
  void notCached_isRememberedPerTorrent() {
    when(torbox.cachedFiles("abc")).thenReturn(Optional.empty());
    service.poll();
    service.poll();
    verify(torbox, times(1)).cachedFiles("abc");
    verify(torbox, never()).addCached(anyString());
    assertThat(store.marks).containsKey("not-cached:abc");
  }

  @Test
  void rateLimited_skipsWithoutCallingTorbox() {
    store.allow = false;
    service.poll();
    verifyNoInteractions(torbox);
    assertThat(store.marks).isEmpty(); // tried again on the next poll
  }

  @Test
  void requestdlBudgetGone_stopsBeforeAddingTheTorrent() {
    cachedOnTorbox();
    store.linkBudget = 0;
    service.poll();
    verify(torbox).cachedFiles("abc");
    verify(torbox, never()).addCached(anyString());
    assertThat(cf.getMetadata()).isNull();
  }

  @Test
  void torboxErrorMidway_stillRemovesTheTorrent_andBacksOff() {
    cachedOnTorbox();
    when(torbox.downloadLink(77, 9)).thenThrow(new TorboxClient.TorboxException("HTTP 500"));
    service.poll();
    verify(torbox).delete(77);
    assertThat(cf.getMetadata()).isNull();
    assertThat(store.marks).containsKey("skip-file:1");
    service.poll();
    verify(torbox, times(1)).cachedFiles("abc");
  }

  @Test
  void deleteFailing_doesNotLoseTheMetadata() {
    cachedOnTorbox();
    doThrow(new TorboxClient.TorboxException("HTTP 500")).when(torbox).delete(77);
    service.poll();
    assertThat(cf.getMetadata()).isNotNull();
  }

  @Test
  void unreadableFile_noMetadata() {
    cachedOnTorbox();
    when(torbox.downloadLink(77, 9)).thenReturn(tmp.resolve("missing.mkv").toString());
    service.poll();
    assertThat(cf.getMetadata()).isNull();
    verify(torbox).delete(77);
  }

  @Test
  void fileFinishedMeanwhile_metadataNotOverwritten() {
    cachedOnTorbox();
    when(torbox.downloadLink(77, 9)).thenAnswer(i -> {
      cf.markDownloaded("M/m.mkv", "{\"from\":\"qbittorrent\"}");
      return sampleFile;
    });
    service.poll();
    assertThat(cf.getMetadata()).isEqualTo("{\"from\":\"qbittorrent\"}");
  }

  @Test
  void matching() {
    TorrentFile f = new TorrentFile(3, "Show/e01.mkv", 100);
    assertThat(TorboxMetadataService.match(List.of(new TorboxFile(1, "x/other.mkv", 100)), f)).isPresent();
    assertThat(TorboxMetadataService.match(List.of(
        new TorboxFile(1, "Show/e02.mkv", 100), new TorboxFile(2, "Show/E01.mkv", 100)), f))
        .map(TorboxFile::id).contains(2L);
    assertThat(TorboxMetadataService.match(List.of(
        new TorboxFile(1, "a/e02.mkv", 100), new TorboxFile(2, "b/e03.mkv", 100)), f)).isEmpty();
    assertThat(TorboxMetadataService.match(List.of(new TorboxFile(1, "Show/e01.mkv", 99)), f)).isEmpty();
  }

  static class FakeStore implements TorboxStateStore {
    boolean allow = true;
    int linkBudget = 10;
    int calls, linkCalls;
    final Map<String, Duration> marks = new HashMap<>();

    @Override public boolean tryAcquire(int c, int l) {
      if (!allow || linkCalls + l > linkBudget) return false;
      calls += c; linkCalls += l;
      return true;
    }
    @Override public boolean isMarked(String key) { return marks.containsKey(key); }
    @Override public void mark(String key, Duration ttl) { marks.put(key, ttl); }
  }
}
