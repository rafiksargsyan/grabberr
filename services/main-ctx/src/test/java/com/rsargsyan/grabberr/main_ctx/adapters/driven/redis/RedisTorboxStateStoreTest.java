package com.rsargsyan.grabberr.main_ctx.adapters.driven.redis;

import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.net.ServerSocket;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs against a throwaway local redis-server; skipped if there isn't one installed. */
class RedisTorboxStateStoreTest {

  static Process redisProcess;
  static LettuceConnectionFactory factory;
  static StringRedisTemplate template;
  RedisTorboxStateStore store;

  @BeforeAll
  static void startRedis() throws Exception {
    assumeTrue(new File("/usr/local/bin/redis-server").exists() || new File("/usr/bin/redis-server").exists(),
        "redis-server not installed");
    int port;
    try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
    redisProcess = new ProcessBuilder("redis-server", "--port", String.valueOf(port), "--save", "", "--appendonly", "no")
        .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    factory = new LettuceConnectionFactory("localhost", port);
    factory.afterPropertiesSet();
    factory.start();
    template = new StringRedisTemplate(factory);
    for (int i = 0; i < 50; i++) {
      try { template.hasKey("ping"); break; } catch (Exception e) { Thread.sleep(100); }
    }
  }

  @AfterAll
  static void stopRedis() {
    if (factory != null) factory.destroy();
    if (redisProcess != null) redisProcess.destroy();
  }

  @BeforeEach
  void setUp() {
    template.getConnectionFactory().getConnection().serverCommands().flushAll();
    store = new RedisTorboxStateStore(template);
    ReflectionTestUtils.setField(store, "callsPerMinute", 10);
    ReflectionTestUtils.setField(store, "downloadLinkCallsPerMinute", 2);
  }

  @Test
  void limitsAllCalls() {
    assertThat(store.tryAcquire(4, 0)).isTrue();
    assertThat(store.tryAcquire(4, 0)).isTrue();
    assertThat(store.tryAcquire(4, 0)).as("8 + 4 > 10").isFalse();
    assertThat(store.tryAcquire(2, 0)).as("exactly 10").isTrue();
    assertThat(store.tryAcquire(1, 0)).isFalse();
  }

  @Test
  void limitsRequestdlSeparately_andReservesNothingWhenRefused() {
    assertThat(store.tryAcquire(4, 1)).isTrue();
    assertThat(store.tryAcquire(4, 1)).isTrue();
    assertThat(store.tryAcquire(1, 1)).as("third requestdl in a minute").isFalse();
    // the refused call reserved nothing: 2 general calls are still free
    assertThat(store.tryAcquire(2, 0)).isTrue();
    assertThat(store.tryAcquire(1, 0)).isFalse();
  }

  @Test
  void markers() throws Exception {
    assertThat(store.isMarked("not-cached:abc")).isFalse();
    store.mark("not-cached:abc", Duration.ofMillis(300));
    assertThat(store.isMarked("not-cached:abc")).isTrue();
    Thread.sleep(500);
    assertThat(store.isMarked("not-cached:abc")).isFalse();
  }

  @Test
  void redisDown_meansNo() {
    LettuceConnectionFactory dead = new LettuceConnectionFactory("localhost", 1);
    dead.afterPropertiesSet();
    dead.start();
    RedisTorboxStateStore down = new RedisTorboxStateStore(new StringRedisTemplate(dead));
    ReflectionTestUtils.setField(down, "callsPerMinute", 10);
    ReflectionTestUtils.setField(down, "downloadLinkCallsPerMinute", 2);
    assertThat(down.tryAcquire(1, 0)).isFalse();
    assertThat(down.isMarked("x")).isFalse();
    down.mark("x", Duration.ofSeconds(1)); // no exception
    dead.destroy();
  }
}
