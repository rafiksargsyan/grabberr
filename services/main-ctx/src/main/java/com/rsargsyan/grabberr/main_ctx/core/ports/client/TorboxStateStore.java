package com.rsargsyan.grabberr.main_ctx.core.ports.client;

import java.time.Duration;

/** Short-lived TorBox bookkeeping (rate limits, skip markers), shared by all grabberr instances. */
public interface TorboxStateStore {

  /**
   * Reserves {@code calls} TorBox API calls, {@code downloadLinkCalls} of them requestdl calls,
   * within the per-minute limits. Either all are reserved or none. False if a limit would be
   * exceeded or the store can't be reached.
   */
  boolean tryAcquire(int calls, int downloadLinkCalls);

  /** False if the store can't be reached. */
  boolean isMarked(String key);

  /** Best effort: does nothing if the store can't be reached. */
  void mark(String key, Duration ttl);
}
