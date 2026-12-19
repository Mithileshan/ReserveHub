package com.reservehub;

import jakarta.persistence.*;
import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

@Entity
@Table(name = "accounts")
class Account {
  @Id UUID id;
  String name;
  String passwordHash;
  String role;

  protected Account() {}

  Account(String name, String hash, String role) {
    id = UUID.randomUUID();
    this.name = name;
    passwordHash = hash;
    this.role = role;
  }
}

interface Accounts extends JpaRepository<Account, UUID> {
  Optional<Account> findByName(String name);
}
