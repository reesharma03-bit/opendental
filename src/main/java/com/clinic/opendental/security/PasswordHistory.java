package com.clinic.opendental.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * A person's previous passwords, as BCrypt hashes only, so a password change can't go back to
 * one of the last {@value #REMEMBERED} (the current one is checked separately). A password is
 * remembered when it is replaced, so only people who already exist are ever written. Kept in {@code app_user_password_history}
 * (supabase-password-history.sql). Until that table exists the check is skipped, with a warning
 * in the log, rather than stopping anyone from changing their password. Each call runs in its own
 * transaction, so a missing table can't abort the sign-up or password change around it.
 */
@Component
@Slf4j
public class PasswordHistory {

    static final int REMEMBERED = 5;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate own;
    private volatile boolean warned;

    public PasswordHistory(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.own = new TransactionTemplate(transactions);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** The newest hashes first, at most {@value #REMEMBERED}; none when the table isn't there yet. */
    public List<String> recent(UUID userId) {
        try {
            List<String> hashes = own.execute(status -> jdbc.queryForList("""
                    SELECT password_hash FROM app_user_password_history
                    WHERE user_id = ? ORDER BY created_at DESC LIMIT ?
                    """, String.class, userId, REMEMBERED));
            return hashes == null ? List.of() : hashes;
        } catch (DataAccessException e) {
            warnOnce(e);
            return List.of();
        }
    }

    /** Remembers {@code hash}, a password just replaced, and forgets the ones beyond the last few. */
    public void remember(UUID userId, String hash) {
        try {
            own.executeWithoutResult(status -> {
                jdbc.update("INSERT INTO app_user_password_history (user_id, password_hash) VALUES (?, ?)", userId, hash);
                jdbc.update("""
                        DELETE FROM app_user_password_history WHERE user_id = ? AND id NOT IN (
                            SELECT id FROM app_user_password_history WHERE user_id = ? ORDER BY created_at DESC LIMIT ?)
                        """, userId, userId, REMEMBERED);
            });
        } catch (DataAccessException e) {
            warnOnce(e);
        }
    }

    private void warnOnce(DataAccessException e) {
        if (!warned) {
            warned = true;
            log.warn("Password history is off until supabase-password-history.sql is applied: {}", e.getMostSpecificCause().getMessage());
        }
    }
}
