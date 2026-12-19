package com.reservehub;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class RateLimitTest {
  final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
  final AtomicLong now = new AtomicLong(1_000_000);
  final Map<String, long[]> windows = new ConcurrentHashMap<>();
  RateLimiter limiter;
  RateLimitInterceptor interceptor;

  @BeforeEach
  void setUp() {
    limiter = spy(new RateLimiter(mock(StringRedisTemplate.class), metrics));
    limiter.clock = now::get;
    limiter.enabled = true;
    limiter.authLimit = 2;
    limiter.authWindowSeconds = 60;
    limiter.userLimit = 3;
    limiter.userWindowSeconds = 2;
    limiter.localMaxKeys = 2;
    limiter.trustedProxiesConfig = "";
    doAnswer(
            invocation -> {
              String key = invocation.getArgument(0);
              long windowMs = invocation.getArgument(1);
              long[] state =
                  windows.compute(
                      key,
                      (k, old) -> {
                        if (old == null || now.get() >= old[1])
                          return new long[] {1, now.get() + windowMs};
                        return new long[] {old[0] + 1, old[1]};
                      });
              return new long[] {state[0], Math.max(1, state[1] - now.get())};
            })
        .when(limiter)
        .redisWindow(anyString(), anyLong());
    interceptor = new RateLimitInterceptor(limiter);
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void allowsBelowLimitRejectsAboveAndResetsAfterWindow() {
    assertEquals(1, limiter.check("auth", "ip:1.2.3.4", 2, 60).remaining());
    assertTrue(limiter.check("auth", "ip:1.2.3.4", 2, 60).allowed());
    RateLimiter.Decision rejected = limiter.check("auth", "ip:1.2.3.4", 2, 60);
    assertFalse(rejected.allowed());
    assertEquals(0, rejected.remaining());
    assertEquals(60, rejected.retryAfterSeconds());
    assertEquals(1.0, metrics.counter("reservation.rate_limit.rejected", "scope", "auth").count());
    now.addAndGet(60_001);
    assertTrue(limiter.check("auth", "ip:1.2.3.4", 2, 60).allowed());
  }

  @Test
  void isolatesUsersAndScopes() {
    assertTrue(limiter.check("user", "user:a", 1, 60).allowed());
    assertFalse(limiter.check("user", "user:a", 1, 60).allowed());
    assertTrue(limiter.check("user", "user:b", 1, 60).allowed());
    assertTrue(limiter.check("auth", "ip:1.2.3.4", 1, 60).allowed());
    assertTrue(limiter.check("user", "ip:1.2.3.4", 1, 60).allowed());
  }

  @Test
  void redisFailureFallsBackToBoundedLocalState() {
    doThrow(new RedisConnectionFailureException("down"))
        .when(limiter)
        .redisWindow(anyString(), anyLong());
    assertTrue(limiter.check("user", "user:a", 2, 2).allowed());
    assertTrue(limiter.check("user", "user:a", 2, 2).allowed());
    RateLimiter.Decision rejected = limiter.check("user", "user:a", 2, 2);
    assertFalse(rejected.allowed());
    assertTrue(rejected.retryAfterSeconds() >= 1 && rejected.retryAfterSeconds() <= 2);
    assertEquals(3.0, metrics.counter("reservation.rate_limit.failures", "scope", "user").count());
    now.addAndGet(2_001);
    assertTrue(limiter.check("user", "user:a", 2, 2).allowed());
    for (int i = 0; i < 5; i++) limiter.check("user", "extra-" + i, 2, 2);
    assertTrue(limiter.local.size() <= limiter.localMaxKeys);
  }

  @Test
  void concurrentFallbackRequestsAdmitExactlyTheLimit() throws Exception {
    doThrow(new RedisConnectionFailureException("down"))
        .when(limiter)
        .redisWindow(anyString(), anyLong());
    int clients = 20;
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(clients);
    List<Boolean> results = Collections.synchronizedList(new ArrayList<>());
    ExecutorService pool = Executors.newFixedThreadPool(clients);
    try {
      for (int i = 0; i < clients; i++) {
        pool.submit(
            () -> {
              try {
                start.await();
                results.add(limiter.check("user", "user:race", 5, 60).allowed());
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                done.countDown();
              }
            });
      }
      start.countDown();
      assertTrue(done.await(10, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
    assertEquals(5, results.stream().filter(Boolean::booleanValue).count());
    assertEquals(15, results.stream().filter(v -> !v).count());
  }

  @Test
  void disabledLimiterAllowsEverything() {
    limiter.enabled = false;
    for (int i = 0; i < 10; i++) assertTrue(limiter.check("auth", "ip:1.2.3.4", 1, 60).allowed());
    verify(limiter, never()).redisWindow(anyString(), anyLong());
  }

  @Test
  void forwardedHeaderIsIgnoredUnlessPeerIsTrusted() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setRemoteAddr("10.0.0.5");
    request.addHeader("X-Forwarded-For", "203.0.113.9");
    assertEquals("10.0.0.5", limiter.clientIp(request));
    limiter.trustedProxiesConfig = "10.0.0.5";
    assertEquals("203.0.113.9", limiter.clientIp(request));
    limiter.trustedProxiesConfig = "10.0.0.0/24";
    assertEquals("203.0.113.9", limiter.clientIp(request));
    request.addHeader("X-Forwarded-For", "198.51.100.1, 203.0.113.9");
    assertEquals("203.0.113.9", limiter.clientIp(request));
    limiter.trustedProxiesConfig = "not-an-ip";
    assertEquals("10.0.0.5", limiter.clientIp(request));
  }

  @Test
  void interceptorLimitsAuthByIpAndReservationsByUser() throws Exception {
    MockHttpServletRequest login = new MockHttpServletRequest("POST", "/api/v1/auth/login");
    login.setRemoteAddr("127.0.0.1");
    assertTrue(interceptor.preHandle(login, new MockHttpServletResponse(), new Object()));
    assertTrue(interceptor.preHandle(login, new MockHttpServletResponse(), new Object()));
    MockHttpServletResponse blocked = new MockHttpServletResponse();
    MockHttpServletRequest spoofed = new MockHttpServletRequest("POST", "/api/v1/auth/login");
    spoofed.setRemoteAddr("127.0.0.1");
    spoofed.addHeader("X-Forwarded-For", "203.0.113.9");
    assertFalse(interceptor.preHandle(spoofed, blocked, new Object()));
    assertEquals(429, blocked.getStatus());
    assertEquals("60", blocked.getHeader("Retry-After"));
    assertTrue(blocked.getContentAsString().contains("rate_limited"));
    assertEquals("0", blocked.getHeader("X-RateLimit-Remaining"));

    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken("user-1", "token", Collections.emptyList()));
    MockHttpServletRequest read = new MockHttpServletRequest("GET", "/api/v1/reservations");
    for (int i = 0; i < 3; i++)
      assertTrue(interceptor.preHandle(read, new MockHttpServletResponse(), new Object()));
    MockHttpServletResponse userBlocked = new MockHttpServletResponse();
    assertFalse(interceptor.preHandle(read, userBlocked, new Object()));
    assertEquals(429, userBlocked.getStatus());
    assertEquals("2", userBlocked.getHeader("Retry-After"));

    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken("user-2", "token", Collections.emptyList()));
    assertTrue(interceptor.preHandle(read, new MockHttpServletResponse(), new Object()));
  }

  @Test
  void adminAndHealthPathsAreNotLimited() {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", "token", Collections.emptyList()));
    MockHttpServletRequest admin = new MockHttpServletRequest("GET", "/api/v1/admin/statistics");
    for (int i = 0; i < 10; i++)
      assertTrue(interceptor.preHandle(admin, new MockHttpServletResponse(), new Object()));
    MockHttpServletRequest health = new MockHttpServletRequest("GET", "/actuator/health");
    for (int i = 0; i < 10; i++)
      assertTrue(interceptor.preHandle(health, new MockHttpServletResponse(), new Object()));
  }
}
