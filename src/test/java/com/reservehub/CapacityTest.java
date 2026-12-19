package com.reservehub;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
class CapacityTest {
  @Container static PostgreSQLContainer pg = new PostgreSQLContainer("postgres:17-alpine");

  @BeforeAll
  static void schema() throws Exception {
    org.flywaydb.core.Flyway.configure()
        .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
        .load()
        .migrate();
    try (var c = open();
        var s = c.createStatement()) {
      s.execute("insert into resources(name,capacity) values('Table',1)");
      s.execute(
          "insert into slots(resource,capacity,starts,ends) select id,capacity,now(),now()+interval '1 hour' from resources");
      s.execute(
          "insert into accounts(id,name,password_hash,role) select gen_random_uuid(),i::text,'unused','USER' from generate_series(1,2)i");
    }
  }

  static Connection open() throws SQLException {
    return DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
  }

  @Test
  void exclusive() throws Exception {
    try (var c = open();
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      var e =
          assertThrows(
              SQLException.class,
              () ->
                  s.execute(
                      "insert into reservations(owner,slot,capacity,status) select a.id,s.id,1,'CONFIRMED' from accounts a cross join slots s"));
      assertEquals("23505", e.getSQLState());
      c.rollback();
    }
  }

  @Test
  void concurrentAllocation() throws Exception {
    var gate = new CyclicBarrier(2);
    var pool = Executors.newFixedThreadPool(2);
    try {
      Callable<Integer> allocate =
          () -> {
            try (var c = open();
                var s = c.createStatement()) {
              c.setAutoCommit(false);
              s.setQueryTimeout(10);
              gate.await(10, TimeUnit.SECONDS);
              int changed =
                  s.executeUpdate("update slots set reserved=reserved+1 where reserved<capacity");
              c.commit();
              return changed;
            }
          };
      var first = pool.submit(allocate);
      var second = pool.submit(allocate);
      assertEquals(1, first.get(20, TimeUnit.SECONDS) + second.get(20, TimeUnit.SECONDS));
      try (var c = open();
          var s = c.createStatement();
          var r = s.executeQuery("select reserved,capacity from slots")) {
        assertTrue(r.next());
        assertEquals(1, r.getInt(1));
        assertEquals(1, r.getInt(2));
      }
    } finally {
      pool.shutdownNow();
      try (var c = open();
          var s = c.createStatement()) {
        s.executeUpdate("update slots set reserved=0");
      }
    }
  }

  @Test
  void rollback() throws Exception {
    try (var c = open();
        var s = c.createStatement()) {
      c.setAutoCommit(false);
      assertEquals(1, s.executeUpdate("update slots set reserved=1"));
      var e = assertThrows(SQLException.class, () -> s.execute("update slots set reserved=2"));
      assertEquals("23514", e.getSQLState());
      c.rollback();
      var r = s.executeQuery("select reserved from slots");
      assertTrue(r.next());
      assertEquals(0, r.getInt(1));
    }
  }
}
