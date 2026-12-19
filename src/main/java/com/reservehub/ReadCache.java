package com.reservehub;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

@Component
class ReadCache {
  final StringRedisTemplate redis;
  final ObjectMapper json;
  final MeterRegistry metrics;

  @Value("${CACHE_SECONDS:30}")
  int ttl;

  ReadCache(StringRedisTemplate client, ObjectMapper mapper, MeterRegistry metrics) {
    redis = client;
    json = mapper;
    this.metrics = metrics;
  }

  String key(String type, UUID id, long rev) {
    return "reservehub:" + type + ":" + id + ":" + rev;
  }

  ResponseEntity<String> read(
      String type, UUID id, long rev, boolean fresh, Supplier<Object> query) {
    String k = key(type, id, rev);
    String outcome = fresh ? "bypass" : "miss";
    if (!fresh) {
      try {
        String hit = redis.opsForValue().get(k);
        if (hit != null) return result(hit, "hit");
      } catch (org.springframework.dao.DataAccessException e) {
        outcome = "offline";
      }
    }
    String body;
    try {
      body = json.writeValueAsString(query.get());
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
    if (outcome.equals("miss"))
      try {
        redis.opsForValue().set(k, body, Duration.ofSeconds(ttl));
      } catch (org.springframework.dao.DataAccessException e) {
        outcome = "offline";
      }
    return result(body, outcome);
  }

  ResponseEntity<String> result(String body, String outcome) {
    metrics.counter("reservation.cache", "result", outcome).increment();
    return ResponseEntity.ok()
        .contentType(MediaType.APPLICATION_JSON)
        .header("X-Cache", outcome)
        .body(body);
  }

  void invalidate(UUID id, long old) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          public void afterCommit() {
            try {
              redis.delete(java.util.List.of(key("resource", id, old), key("slots", id, old)));
            } catch (org.springframework.dao.DataAccessException e) {
              metrics.counter("reservation.cache.invalidation.failed").increment();
            }
          }
        });
  }
}
