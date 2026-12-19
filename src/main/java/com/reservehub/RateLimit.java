package com.reservehub;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Configurable request rate limiting. Authentication endpoints are limited per client IP; other API
 * operations are limited per authenticated user. Counters live in Redis so replicas share one
 * window. If Redis is unavailable, a bounded per-process fallback enforces the same limits. A
 * forwarded IP header is used only when the direct peer is in the trusted-proxy list.
 */
@Component
class RateLimiter {
  private static final String LUA =
      "local current = redis.call('INCR', KEYS[1]) "
          + "if current == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end "
          + "return tostring(current) .. ':' .. tostring(redis.call('PTTL', KEYS[1]))";
  private static final DefaultRedisScript<String> SCRIPT =
      new DefaultRedisScript<>(LUA, String.class);

  private final StringRedisTemplate redis;
  private final MeterRegistry metrics;
  final ConcurrentHashMap<String, Window> local = new ConcurrentHashMap<>();
  LongSupplier clock = System::currentTimeMillis;

  @Value("${rate.limit.enabled:true}")
  boolean enabled;

  @Value("${rate.limit.auth.requests:10}")
  int authLimit;

  @Value("${rate.limit.auth.window-seconds:60}")
  int authWindowSeconds;

  @Value("${rate.limit.user.requests:120}")
  int userLimit;

  @Value("${rate.limit.user.window-seconds:60}")
  int userWindowSeconds;

  @Value("${rate.limit.local-max-keys:10000}")
  int localMaxKeys;

  @Value("${rate.limit.trusted-proxies:}")
  String trustedProxiesConfig = "";

  RateLimiter(StringRedisTemplate redis, MeterRegistry metrics) {
    this.redis = redis;
    this.metrics = metrics;
  }

  record Window(long count, long resetAt) {}

  record Decision(boolean allowed, long limit, long remaining, long retryAfterSeconds) {}

  Decision check(String scope, String identity, int limit, int windowSeconds) {
    if (!enabled) return new Decision(true, limit, limit, 0);
    long windowMs = windowSeconds * 1000L;
    String key = "reservehub:rate:" + scope + ":" + identity;
    long count;
    long retryMs;
    try {
      long[] window = redisWindow(key, windowMs);
      count = window[0];
      retryMs = window[1];
    } catch (RuntimeException e) {
      metrics.counter("reservation.rate_limit.failures", "scope", scope).increment();
      Window updated = localWindow(key, windowMs);
      count = updated.count();
      retryMs = updated.resetAt() - clock.getAsLong();
    }
    boolean allowed = count <= limit;
    metrics
        .counter(
            "reservation.rate_limit.requests",
            "scope",
            scope,
            "decision",
            allowed ? "allowed" : "rejected")
        .increment();
    if (!allowed) metrics.counter("reservation.rate_limit.rejected", "scope", scope).increment();
    long remaining = Math.max(0, limit - count);
    long retrySeconds = allowed ? 0 : Math.max(1, (retryMs + 999) / 1000);
    return new Decision(allowed, limit, remaining, retrySeconds);
  }

  long[] redisWindow(String key, long windowMs) {
    String raw = redis.execute(SCRIPT, List.of(key), String.valueOf(windowMs));
    if (raw == null) throw new IllegalStateException("Empty rate window");
    String[] parts = raw.split(":");
    if (parts.length != 2) throw new IllegalStateException("Invalid rate window");
    return new long[] {Long.parseLong(parts[0]), Math.max(1, Long.parseLong(parts[1]))};
  }

  Window localWindow(String key, long windowMs) {
    long now = clock.getAsLong();
    boolean[] created = {false};
    Window value =
        local.compute(
            key,
            (k, old) -> {
              if (old == null || now >= old.resetAt()) {
                created[0] = old == null;
                return new Window(1, now + windowMs);
              }
              return new Window(old.count() + 1, old.resetAt());
            });
    if (created[0]) boundLocal(now);
    return value;
  }

  /** Keep fallback state bounded: drop expired entries first, then the entry closest to expiry. */
  void boundLocal(long now) {
    if (local.size() <= localMaxKeys) return;
    local.entrySet().removeIf(e -> now >= e.getValue().resetAt());
    while (local.size() > localMaxKeys) {
      local.entrySet().stream()
          .min(Comparator.comparingLong(e -> e.getValue().resetAt()))
          .ifPresent(e -> local.remove(e.getKey(), e.getValue()));
    }
  }

  boolean trustedProxy(String address) {
    if (address == null || trustedProxiesConfig == null || trustedProxiesConfig.isBlank())
      return false;
    String normalized = address.trim();
    return Arrays.stream(trustedProxiesConfig.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .anyMatch(rule -> matchesProxy(rule, normalized));
  }

  static boolean matchesProxy(String rule, String address) {
    if (rule.equals(address)) return true;
    int slash = rule.indexOf('/');
    if (slash < 0) return false;
    try {
      byte[] network = ipv4(rule.substring(0, slash));
      byte[] candidate = ipv4(address);
      int prefix = Integer.parseInt(rule.substring(slash + 1));
      if (network == null || candidate == null || prefix < 0 || prefix > 32) return false;
      int bits = 0;
      for (int i = 0; i < 4 && bits < prefix; i++) {
        int take = Math.min(8, prefix - bits);
        int mask = (0xFF << (8 - take)) & 0xFF;
        if ((network[i] & mask) != (candidate[i] & mask)) return false;
        bits += take;
      }
      return true;
    } catch (RuntimeException e) {
      return false;
    }
  }

  static byte[] ipv4(String value) {
    String[] parts = value.split("\\.");
    if (parts.length != 4) return null;
    byte[] out = new byte[4];
    try {
      for (int i = 0; i < 4; i++) {
        int octet = Integer.parseInt(parts[i]);
        if (octet < 0 || octet > 255) return null;
        out[i] = (byte) octet;
      }
      return out;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  String clientIp(HttpServletRequest request) {
    String peer = request.getRemoteAddr();
    if (trustedProxy(peer)) {
      String forwarded = request.getHeader("X-Forwarded-For");
      if (forwarded != null && !forwarded.isBlank()) {
        String[] entries = forwarded.split(",");
        for (int i = entries.length - 1; i >= 0; i--) {
          String candidate = entries[i].trim();
          if (!candidate.isEmpty() && !trustedProxy(candidate)) return candidate;
        }
        return entries[0].trim();
      }
    }
    return peer == null ? "unknown" : peer;
  }
}

class RateLimitInterceptor implements HandlerInterceptor {
  private final RateLimiter limiter;

  RateLimitInterceptor(RateLimiter limiter) {
    this.limiter = limiter;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    String path = request.getRequestURI();
    boolean auth = path.startsWith("/api/v1/auth/") || path.equals("/api/v1/auth");
    boolean user =
        path.equals("/api/v1/reservations")
            || path.startsWith("/api/v1/reservations/")
            || path.equals("/api/v1/resources")
            || path.startsWith("/api/v1/resources/");
    if (!auth && !user) return true;
    String scope;
    String identity;
    int limit;
    int window;
    if (auth) {
      scope = "auth";
      identity = "ip:" + limiter.clientIp(request);
      limit = limiter.authLimit;
      window = limiter.authWindowSeconds;
    } else {
      scope = "user";
      Authentication actor = SecurityContextHolder.getContext().getAuthentication();
      boolean identified =
          actor != null
              && actor.isAuthenticated()
              && !(actor instanceof AnonymousAuthenticationToken)
              && actor.getName() != null;
      identity = identified ? "user:" + actor.getName() : "ip:" + limiter.clientIp(request);
      limit = limiter.userLimit;
      window = limiter.userWindowSeconds;
    }
    RateLimiter.Decision decision = limiter.check(scope, identity, limit, window);
    response.setHeader("X-RateLimit-Limit", String.valueOf(decision.limit()));
    response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
    if (decision.allowed()) return true;
    response.setStatus(429);
    response.setHeader("Retry-After", String.valueOf(decision.retryAfterSeconds()));
    response.setContentType("application/json");
    try {
      response
          .getWriter()
          .write(
              "{\"error\":\"rate_limited\",\"scope\":\""
                  + scope
                  + "\",\"retryAfter\":"
                  + decision.retryAfterSeconds()
                  + "}");
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Could not write rate limit response", e);
    }
    return false;
  }
}

@Configuration
class RateLimitConfig implements WebMvcConfigurer {
  private final RateLimitInterceptor interceptor;

  RateLimitConfig(RateLimiter limiter) {
    interceptor = new RateLimitInterceptor(limiter);
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
        .addInterceptor(interceptor)
        .addPathPatterns("/api/v1/auth/**", "/api/v1/reservations/**", "/api/v1/resources/**");
  }
}
