package com.reservehub;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.*;
import java.util.*;
import org.slf4j.MDC;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "Bearer")
@RestController
@RequestMapping("/api/v1")
class Catalog {
  final JdbcTemplate db;
  final ReadCache cache;

  Catalog(JdbcTemplate db, ReadCache cache) {
    this.db = db;
    this.cache = cache;
  }

  record Resource(@NotBlank @Size(max = 100) String name, @Min(1) @Max(1000) int capacity) {}

  record Patch(
      @Size(min = 1, max = 100) String name, @Min(1) @Max(1000) Integer capacity, Boolean active) {}

  record Window(@NotNull Instant starts, @NotNull Instant ends) {}

  static UUID owner(Authentication auth) {
    return UUID.fromString(auth.getName());
  }

  static ResponseStatusException conflict() {
    return new ResponseStatusException(HttpStatus.CONFLICT);
  }

  void audit(UUID actor, UUID subject, String action) {
    db.update(
        "insert into audit(actor,subject,action,correlation) values(?,?,?,?)",
        actor,
        subject,
        action,
        MDC.get("correlation"));
  }

  void changed(UUID id) {
    var rev =
        db.queryForObject(
            "update resources set revision=revision+1 where id=? returning revision",
            Long.class,
            id);
    cache.invalidate(id, rev - 1);
  }

  long revision(UUID id) {
    return db.queryForObject(
        "select revision from resources where id=? and active", Long.class, id);
  }

  @GetMapping("/resources")
  public List<?> list() {
    return db.queryForList("select id,name,capacity from resources where active order by name,id");
  }

  @GetMapping("/resources/{id}")
  public ResponseEntity<String> resource(
      @PathVariable UUID id, @RequestParam(defaultValue = "false") boolean fresh) {
    return cache.read(
        "resource",
        id,
        revision(id),
        fresh,
        () -> db.queryForMap("select id,name,capacity from resources where id=? and active", id));
  }

  @GetMapping("/resources/{id}/availability")
  public ResponseEntity<String> availability(
      @PathVariable UUID id,
      @RequestParam(defaultValue = "false") boolean fresh,
      @RequestParam(required = false) Instant from,
      @RequestParam(required = false) Instant until) {
    return cache.read(
        "slots",
        id,
        revision(id),
        fresh || from != null || until != null,
        () ->
            db.queryForList(
                "select id,starts,ends,capacity,reserved,capacity-reserved as available from slots where resource=? and starts>clock_timestamp() and starts>=? and starts<? order by starts",
                id,
                java.sql.Timestamp.from(from == null ? Instant.EPOCH : from),
                java.sql.Timestamp.from(
                    until == null ? Instant.parse("9999-01-01T00:00:00Z") : until)));
  }

  @PostMapping("/admin/resources")
  @ResponseStatus(HttpStatus.CREATED)
  @Transactional
  public Map<String, Object> create(Authentication actor, @RequestBody @Valid Resource resource) {
    var row =
        db.queryForMap(
            "insert into resources(name,capacity) values(?,?) returning *",
            resource.name(),
            resource.capacity());
    audit(owner(actor), (UUID) row.get("id"), "CREATE");
    return row;
  }

  @PatchMapping("/admin/resources/{id}")
  @Transactional
  public Map<String, Object> patch(
      Authentication actor, @PathVariable UUID id, @RequestBody @Valid Patch patch) {
    db.queryForMap("select id from resources where id=? for update", id);
    if (patch.name() != null && patch.name().isBlank()) throw new IllegalArgumentException();
    if (Boolean.FALSE.equals(patch.active())
        && db.queryForObject(
            "select exists(select 1 from slots where resource=? and reserved>0 and ends>clock_timestamp())",
            Boolean.class,
            id)) throw conflict();
    if (patch.capacity() != null
        && db.queryForObject(
            "select exists(select 1 from slots where resource=? and reserved>?)",
            Boolean.class,
            id,
            patch.capacity())) throw conflict();
    db.update(
        "update resources set name=coalesce(?,name),capacity=coalesce(?,capacity),active=coalesce(?,active) where id=?",
        patch.name(),
        patch.capacity(),
        patch.active(),
        id);
    changed(id);
    audit(owner(actor), id, "UPDATE");
    return db.queryForMap("select * from resources where id=?", id);
  }

  @PostMapping("/admin/resources/{id}/slots")
  @ResponseStatus(HttpStatus.CREATED)
  @Transactional
  public Map<String, Object> slot(
      Authentication actor, @PathVariable UUID id, @Valid @RequestBody Window window) {
    if (!window.starts().isAfter(Instant.now()) || !window.ends().isAfter(window.starts()))
      throw new IllegalArgumentException();
    var capacity =
        db.queryForObject(
            "select capacity from resources where id=? and active for update", Integer.class, id);
    var start = java.sql.Timestamp.from(window.starts());
    var end = java.sql.Timestamp.from(window.ends());
    if (db.queryForObject(
        "select exists(select 1 from slots where resource=? and starts<? and ends>?)",
        Boolean.class,
        id,
        end,
        start)) throw conflict();
    var slot =
        db.queryForMap(
            "insert into slots(resource,capacity,starts,ends) values(?,?,?,?) returning *",
            id,
            capacity,
            start,
            end);
    changed(id);
    audit(owner(actor), (UUID) slot.get("id"), "SLOT");
    return slot;
  }

  @GetMapping("/admin/statistics")
  public Map<String, Object> stats() {
    return Map.of(
        "counts",
        db.queryForList(
            "select status,count(*) as total from reservations group by status order by status"),
        "resources",
        db.queryForList(
            "select r.id,r.name,r.active,count(s.id) as slots,coalesce(sum(s.reserved),0) as reserved from resources r left join slots s on r.id=s.resource group by r.id order by r.name"));
  }
}
