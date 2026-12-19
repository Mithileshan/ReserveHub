package com.reservehub;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

class AccessTest {
  @Test
  void expired() {
    var security = new Security();
    var key = security.key(UUID.randomUUID().toString());
    var claims =
        JwtClaimsSet.builder()
            .subject("expired")
            .issuer(Security.ISSUER)
            .issuedAt(Instant.now().minusSeconds(100))
            .expiresAt(Instant.now().minusSeconds(10))
            .build();
    String token =
        security
            .encoder(key)
            .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
            .getTokenValue();
    assertThrows(JwtValidationException.class, () -> security.decoder(key).decode(token));
  }

  @Test
  void password() {
    var bcrypt = new Security().hash();
    String password = UUID.randomUUID().toString();
    String hash = bcrypt.encode(password);
    assertNotEquals(hash, password);
    assertTrue(bcrypt.matches(password, hash));
  }

  @Test
  void cannotRegisterAdmin() {
    Accounts accounts = mock(Accounts.class);
    Login login = new Login(accounts, new Security().hash(), mock(JwtEncoder.class));
    assertThrows(
        IllegalArgumentException.class,
        () -> login.register(new Login.Credentials("Admin", UUID.randomUUID().toString())));
    verifyNoInteractions(accounts);
  }
}
