package com.vishalkumar.paymentengine.repository;

import com.vishalkumar.paymentengine.domain.AccountEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface AccountRepository extends JpaRepository<AccountEntity, UUID> {
}
