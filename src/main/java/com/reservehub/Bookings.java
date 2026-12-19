package com.reservehub;

import static com.reservehub.Catalog.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "Bearer")
@RestController
@RequestMapping("/api/v1/reservations")
class Bookings {
  final JdbcTemplate db;
  final Catalog catalog;

  @Value("${HOLD_SECONDS:120}")
  int holdSeconds;

  @Value("${LEAD_SECONDS:0}")
  int leadSeconds;

  Bookings(JdbcTemplate db, Catalog catalog) {
    this.db = db;
    this.catalog = catalog;
  }

  record Request(@NotNull UUID slot, boolean hold) {}

  @GetMapping
  public List<?> list(Authentication actor) {
    return db.queryForList(
        "select b.*,s.starts,s.ends,r.name from reservations b join slots s on b.slot=s.id join resources r on s.resource=r.id where owner=? order by b.created desc",
        owner(actor));
  }

  Map<String, Object> owned(UUID id, UUID actor) {
    var b = db.queryForMap("select * from reservations where id=?", id);
    if (!b.get("owner").equals(actor)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    return b;
  }

  @GetMapping("/{id}")
  public Map<String, Object> one(Authentication actor, @PathVariable UUID id) {
    var b = owned(id, owner(actor));
    b.put(
        "history",
        db.queryForList("select status,changed from history where reservation=? order by id", id));
    return b;
  }

  Map<String, Object> lock(UUID slot) {
    var resource = db.queryForObject("select resource from slots where id=?", UUID.class, slot);
    var active =
        db.queryForObject(
            "select active from resources where id=? for update", Boolean.class, resource);
    var s =
        db.queryForMap(
            "select *,starts>clock_timestamp()+?*interval '1 second' as eligible from slots where id=? for update",
            leadSeconds,
            slot);
    s.put("active", active);
    return s;
  }

  void record(UUID actor, UUID id, UUID resource, String status) {
    db.update("insert into history(reservation,status) values(?,?)", id, status);
    catalog.audit(actor, id, status);
    catalog.changed(resource);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @Transactional
  public Map<String, Object> reserve(
      Authentication actor,
      @RequestHeader("Idempotency-Key") String key,
      @Valid @RequestBody Request request) {
    if (key.isBlank() || key.length() > 128) throw new IllegalArgumentException();
    UUID user = owner(actor);
    db.queryForList(
        "select pg_advisory_xact_lock(hashtextextended(?,0))", user.toString() + ":" + key);
    var prior =
        db.queryForList(
            "select b.id,b.slot,k.hold from request_keys k join reservations b on b.id=k.reservation where k.owner=? and token=?",
            user,
            key);
    if (!prior.isEmpty()) {
      var old = prior.get(0);
      if (!old.get("slot").equals(request.slot()) || !old.get("hold").equals(request.hold()))
        throw conflict();
      return owned((UUID) old.get("id"), user);
    }
    var s = lock(request.slot());
    if (!(boolean) s.get("active") || !(boolean) s.get("eligible")) throw conflict();
    if (db.update(
            "update slots set reserved=reserved+1 where id=? and reserved<capacity", request.slot())
        != 1) throw conflict();
    String state = request.hold() ? "HELD" : "CONFIRMED";
    var result =
        db.queryForMap(
            "insert into reservations(owner,slot,capacity,status,expires) select ?,id,capacity,?,case when ? then least(starts,clock_timestamp()+?*interval '1 second') end from slots where id=? returning *",
            user,
            state,
            request.hold(),
            holdSeconds,
            request.slot());
    var id = (UUID) result.get("id");
    db.update("insert into request_keys values(?,?,?,?)", user, key, id, request.hold());
    record(user, id, (UUID) s.get("resource"), state);
    return result;
  }

  @PostMapping("/{id}/cancel")
  @Transactional
  public Map<String, Object> cancel(Authentication actor, @PathVariable UUID id) {
    return change(owner(actor), id, "CANCELLED");
  }

  @PostMapping("/{id}/confirm")
  @Transactional
  public Map<String, Object> confirm(Authentication actor, @PathVariable UUID id) {
    return change(owner(actor), id, "CONFIRMED");
  }

  @Transactional
  public void expire(UUID id) {
    change(null, id, "EXPIRED");
  }

  Map<String, Object> change(UUID actor, UUID id, String state) {
    UUID slot =
        (UUID)
            (actor == null
                    ? db.queryForMap("select slot from reservations where id=?", id)
                    : owned(id, actor))
                .get("slot");
    var s = lock(slot);
    var b =
        db.queryForMap(
            "select *,expires<=clock_timestamp() as elapsed from reservations where id=? for update",
            id);
    String old = (String) b.get("status");
    if (old.equals(state)) return b;
    boolean held = old.equals("HELD");
    if (actor == null) {
      if (!held || !Boolean.TRUE.equals(b.get("elapsed"))) return b;
    } else if (!(boolean) s.get("eligible")
        || (!held && !old.equals("CONFIRMED"))
        || (held && (boolean) b.get("elapsed"))) throw conflict();
    if (!state.equals("CONFIRMED")) {
      if (db.update("update slots set reserved=reserved-1 where id=? and reserved>0", slot) != 1)
        throw new IllegalStateException("invalid capacity");
    }
    db.update("update reservations set status=?,expires=null where id=?", state, id);
    record(actor, id, (UUID) s.get("resource"), state);
    return db.queryForMap("select * from reservations where id=?", id);
  }
}

@Component
class Cleanup {
  final Bookings bookings;
  final JdbcTemplate db;

  Cleanup(Bookings bookings, JdbcTemplate db) {
    this.bookings = bookings;
    this.db = db;
  }

  @Scheduled(fixedDelay = 1000)
  public void expire() {
    for (UUID id :
        db.queryForList(
            "select id from reservations where status='HELD' and expires<=now() order by expires limit 100",
            UUID.class)) bookings.expire(id);
  }
}
