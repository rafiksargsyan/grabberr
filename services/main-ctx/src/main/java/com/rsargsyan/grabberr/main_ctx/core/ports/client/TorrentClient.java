package com.rsargsyan.grabberr.main_ctx.core.ports.client;

import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.FileProgress;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.TorrentFile;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface TorrentClient {
  void addTorrent(String infoHash, String downloadUrl);
  void addTorrent(String infoHash, byte[] torrentFileBytes);
  byte[] exportTorrent(String infoHash);
  Optional<List<TorrentFile>> getFiles(String infoHash);
  void disableAllFiles(String infoHash, List<Integer> fileIndices);
  void enableFile(String infoHash, int fileIndex);
  FileProgress getFileProgress(String infoHash, int fileIndex);
  String getRelativeFilePath(String infoHash, int fileIndex);
  /** Re-verifies the torrent's data on disk, so that missing files are noticed and downloaded again. */
  void recheckTorrent(String infoHash);
  void removeTorrent(String infoHash, boolean deleteFiles);
  long getFreeSpaceBytes();
  Optional<String> getTorrentState(String infoHash);
  Optional<Instant> getTorrentAddedOn(String infoHash);
  Map<String, String> getInfoHashV2Map();
}
