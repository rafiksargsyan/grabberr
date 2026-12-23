package com.rsargsyan.grabberr.main_ctx.core.ports.client;

import java.util.List;
import java.util.Optional;

/** TorBox, used only to read the metadata of large files early (see TorboxMetadataService). */
public interface TorboxClient {

  /** The files of the cached torrent, or empty if TorBox doesn't have it cached. */
  Optional<List<TorboxFile>> cachedFiles(String infoHash);

  /** Adds a cached torrent to the account (never starts a download). Returns its torrent id. */
  long addCached(String magnet);

  /** The files of a torrent in the account, with the ids requestdl expects. */
  List<TorboxFile> torrentFiles(long torrentId);

  /** A temporary http link to one file. */
  String downloadLink(long torrentId, long fileId);

  /** Removes the torrent from the account. */
  void delete(long torrentId);

  record TorboxFile(long id, String name, long size) {}

  class TorboxException extends RuntimeException {
    public TorboxException(String message) { super(message); }
  }
}
