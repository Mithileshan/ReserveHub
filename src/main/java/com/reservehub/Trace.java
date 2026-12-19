package com.reservehub;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.util.*;
import org.slf4j.MDC;
import org.springframework.dao.*;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class Trace extends OncePerRequestFilter {
  protected void doFilterInternal(
      HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws java.io.IOException, ServletException {
    String id = UUID.randomUUID().toString();
    res.setHeader("X-Correlation-ID", id);
    try (var ignored = MDC.putCloseable("correlation", id)) {
      chain.doFilter(req, res);
      logger.info(req.getMethod() + " " + res.getStatus());
    }
  }
}

@RestControllerAdvice
class Errors {
  @ExceptionHandler({DataIntegrityViolationException.class, ConcurrencyFailureException.class})
  ResponseEntity<?> conflict() {
    return ResponseEntity.status(409).body(Map.of("error", "Conflict, reload and retry"));
  }

  @ExceptionHandler(EmptyResultDataAccessException.class)
  ResponseEntity<?> missing() {
    return ResponseEntity.status(404).body(Map.of("error", "No matching record"));
  }

  @ExceptionHandler({
    IllegalArgumentException.class,
    org.springframework.web.bind.MethodArgumentNotValidException.class
  })
  ResponseEntity<?> invalid() {
    return ResponseEntity.badRequest().body(Map.of("error", "Invalid request"));
  }
}
