package com.rsargsyan.grabberr.main_ctx.adapters.driven.redis;

import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorboxStateStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Rate limits are sliding one-minute windows (a sorted set of call timestamps per limit), so a
 * burst at a minute boundary can't reach twice the limit. Any Redis failure counts as "no": the
 * TorBox path is skipped and grabberr carries on with qBittorrent alone.
 */
@Slf4j
@Component
public class RedisTorboxStateStore implements TorboxStateStore {

  private static final String PREFIX = "grabberr:torbox:";
  private static final String ALL_CALLS = PREFIX + "rl:all";
  private static final String LINK_CALLS = PREFIX + "rl:requestdl";
  private static final String SEQ = PREFIX + "rl:seq";

  // KEYS: all, requestdl, seq  ARGV: now(ms), window(ms), calls, allLimit, linkCalls, linkLimit
  private static final DefaultRedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
      local now = tonumber(ARGV[1])
      local window = tonumber(ARGV[2])
      local calls = tonumber(ARGV[3])
      local linkCalls = tonumber(ARGV[5])
      redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)
      redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now - window)
      if redis.call('ZCARD', KEYS[1]) + calls > tonumber(ARGV[4]) then return 0 end
      if redis.call('ZCARD', KEYS[2]) + linkCalls > tonumber(ARGV[6]) then return 0 end
      for i = 1, calls do
        redis.call('ZADD', KEYS[1], now, now .. '-' .. redis.call('INCR', KEYS[3]))
      end
      for i = 1, linkCalls do
        redis.call('ZADD', KEYS[2], now, now .. '-' .. redis.call('INCR', KEYS[3]))
      end
      redis.call('PEXPIRE', KEYS[1], window + 1000)
      redis.call('PEXPIRE', KEYS[2], window + 1000)
      return 1
      """, Long.class);

  private static final long WINDOW_MS = 60_000;

  private final StringRedisTemplate redis;

  @Value("${grabberr.torbox.rate-limit-per-minute:200}")
  private int callsPerMinute;

  @Value("${grabberr.torbox.requestdl-rate-limit-per-minute:10}")
  private int downloadLinkCallsPerMinute;

  public RedisTorboxStateStore(StringRedisTemplate redis) {
    this.redis = redis;
  }

  @Override
  public boolean tryAcquire(int calls, int downloadLinkCalls) {
    try {
      Long ok = redis.execute(ACQUIRE, List.of(ALL_CALLS, LINK_CALLS, SEQ),
          String.valueOf(System.currentTimeMillis()), String.valueOf(WINDOW_MS),
          String.valueOf(calls), String.valueOf(callsPerMinute),
          String.valueOf(downloadLinkCalls), String.valueOf(downloadLinkCallsPerMinute));
      return ok != null && ok == 1L;
    } catch (Exception e) {
      log.warn("TorBox rate limit check failed (Redis): {}", e.getMessage());
      return false;
    }
  }

  @Override
  public boolean isMarked(String key) {
    try {
      return Boolean.TRUE.equals(redis.hasKey(PREFIX + key));
    } catch (Exception e) {
      log.warn("TorBox marker check failed (Redis): {}", e.getMessage());
      return false;
    }
  }

  @Override
  public void mark(String key, Duration ttl) {
    try {
      redis.opsForValue().set(PREFIX + key, "1", ttl);
    } catch (Exception e) {
      log.warn("TorBox marker write failed (Redis): {}", e.getMessage());
    }
  }
}
