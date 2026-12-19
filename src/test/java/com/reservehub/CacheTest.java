package com.reservehub;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

class CacheTest {
  final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  final ValueOperations<String, String> values = mock(ValueOperations.class);
  final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
  final ReadCache cache = new ReadCache(redis, new ObjectMapper(), metrics);
  final UUID id = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    cache.ttl = 30;
    when(redis.opsForValue()).thenReturn(values);
  }

  @AfterEach
  void clearTransactions() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void readCachesMissThenServesHitAndFreshBypasses() {
    String key = cache.key("resource", id, 4);
    when(values.get(key)).thenReturn(null).thenReturn("{\"name\":\"Room\"}");
    ResponseEntity<String> miss =
        cache.read("resource", id, 4, false, () -> Map.of("name", "Room"));
    assertEquals("miss", miss.getHeaders().getFirst("X-Cache"));
    verify(values).set(key, "{\"name\":\"Room\"}", Duration.ofSeconds(30));
    ResponseEntity<String> hit =
        cache.read("resource", id, 4, false, () -> Map.of("name", "Other"));
    assertEquals("hit", hit.getHeaders().getFirst("X-Cache"));
    assertEquals("{\"name\":\"Room\"}", hit.getBody());
    ResponseEntity<String> fresh =
        cache.read("resource", id, 4, true, () -> Map.of("name", "Fresh"));
    assertEquals("bypass", fresh.getHeaders().getFirst("X-Cache"));
    verify(values, times(2)).get(key);
  }

  @Test
  void invalidatesOldRevisionKeysOnlyAfterCommit() {
    TransactionSynchronizationManager.initSynchronization();
    cache.invalidate(id, 4);
    verify(redis, never()).delete(anyList());
    List<TransactionSynchronization> synchronizations =
        TransactionSynchronizationManager.getSynchronizations();
    assertEquals(1, synchronizations.size());
    synchronizations.forEach(TransactionSynchronization::afterCommit);
    verify(redis).delete(List.of(cache.key("resource", id, 4), cache.key("slots", id, 4)));
  }

  @Test
  void rolledBackTransactionDoesNotInvalidate() {
    TransactionSynchronizationManager.initSynchronization();
    cache.invalidate(id, 5);
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    verify(redis, never()).delete(anyList());
  }

  @Test
  void redisFailureFallsBackToSourceWithoutWriting() {
    when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
    ResponseEntity<String> offline = cache.read("slots", id, 2, false, () -> Map.of("free", 1));
    assertEquals("offline", offline.getHeaders().getFirst("X-Cache"));
    assertEquals("{\"free\":1}", offline.getBody());
    verify(values, never()).set(anyString(), anyString(), any(Duration.class));
    assertEquals(1.0, metrics.counter("reservation.cache", "result", "offline").count());
  }

  @Test
  void invalidationFailureIsCounted() {
    when(redis.delete(anyList())).thenThrow(new RedisConnectionFailureException("down"));
    TransactionSynchronizationManager.initSynchronization();
    cache.invalidate(id, 3);
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
    verify(redis).delete(anyList());
    assertEquals(1.0, metrics.counter("reservation.cache.invalidation.failed").count());
  }
}
