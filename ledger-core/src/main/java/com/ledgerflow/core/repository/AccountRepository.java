package com.ledgerflow.core.repository;

import com.ledgerflow.core.model.Account;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import java.util.Collection;
import java.util.List;

public interface AccountRepository extends JpaRepository<Account, Long> {
    // SELECT ... FOR NO KEY UPDATE. The fixed order stops A->B and B->A transfers from deadlocking.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM Account a WHERE a.accountNumber IN :accountNumbers ORDER BY a.accountNumber")
    List<Account> lockByAccountNumbers(Collection<String> accountNumbers);
}
