package com.clinic.opendental.security;

import com.clinic.opendental.exception.ApiException;
import com.clinic.opendental.model.Clinic;
import com.clinic.opendental.repository.ClinicRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Sign-in, password rules and user administration. */
@Service
@Slf4j
public class UserService {

    static final int MIN_PASSWORD_LENGTH = PasswordRules.MIN_LENGTH;

    private final AppUserRepository users;
    private final ClinicRepository clinics;
    private final PasswordEncoder passwords;
    private final AuditService audit;
    private final PasswordHistory history;
    private final int maxFailedAttempts;
    private final Duration lockout;
    /** Compared against when the email is unknown, so a wrong email takes as long as a wrong password. */
    private final String dummyHash;

    public UserService(AppUserRepository users, ClinicRepository clinics, PasswordEncoder passwords, AuditService audit,
                       PasswordHistory history,
                       @Value("${auth.max-failed-attempts:5}") int maxFailedAttempts,
                       @Value("${auth.lockout-minutes:15}") long lockoutMinutes) {
        this.users = users;
        this.clinics = clinics;
        this.passwords = passwords;
        this.audit = audit;
        this.history = history;
        this.maxFailedAttempts = maxFailedAttempts;
        this.lockout = Duration.ofMinutes(lockoutMinutes);
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    // ------------------------------------------------------------------ signing in

    /**
     * Not one transaction on purpose: a failed attempt ends in an exception, and the
     * attempt counter, lock-out and audit entry must still be saved.
     */
    public AppUser signIn(String email, String password, HttpServletRequest request) {
        String cleanEmail = email == null ? "" : email.trim();
        AppUser user = users.findByEmail(cleanEmail).orElse(null);
        if (user == null) {
            passwords.matches(password == null ? "" : password, dummyHash);
            audit.record("LOGIN_FAILED", "unknown email", null, cleanEmail, request);
            throw wrongCredentials();
        }
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now())) {
            audit.record("LOGIN_FAILED", "account locked", user.getId(), user.getEmail(), request);
            long minutes = Math.max(1, Duration.between(LocalDateTime.now(), user.getLockedUntil()).toMinutes() + 1);
            throw new ApiException(HttpStatus.UNAUTHORIZED,
                    "Too many failed attempts. Try again in " + minutes + " minute" + (minutes == 1 ? "" : "s") + ".");
        }
        if (!passwords.matches(password == null ? "" : password, user.getPasswordHash()) || !user.isActive()) {
            if (user.isActive()) {
                user.setFailedAttempts(user.getFailedAttempts() + 1);
                if (user.getFailedAttempts() >= maxFailedAttempts) {
                    user.setLockedUntil(LocalDateTime.now().plus(lockout));
                    user.setFailedAttempts(0);
                    audit.record("ACCOUNT_LOCKED", "after " + maxFailedAttempts + " failed attempts", user.getId(), user.getEmail(), request);
                }
                users.save(user);
            }
            audit.record("LOGIN_FAILED", user.isActive() ? "wrong password" : "inactive account", user.getId(), user.getEmail(), request);
            throw wrongCredentials();
        }
        user.setFailedAttempts(0);
        user.setLockedUntil(null);
        user.setLastLoginAt(LocalDateTime.now());
        users.save(user);
        audit.record("LOGIN", null, user.getId(), user.getEmail(), request);
        return user;
    }

    private static ApiException wrongCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "Email or password is incorrect.");
    }

    /**
     * Not one transaction on purpose, as for {@link #signIn}: a wrong current password counts as a
     * failed attempt (so this form can't be used to guess it) and that must be saved although the
     * change is refused. Other sessions of this person end once the password changes (the session
     * token carries {@link TokenService#passwordStamp}); the caller gets a new session.
     */
    public AppUser changePassword(UUID userId, String current, String next, HttpServletRequest request) {
        AppUser user = find(userId);
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now())) {
            audit.record("PASSWORD_CHANGE_FAILED", "account locked", user.getId(), user.getEmail(), request);
            throw new ApiException(HttpStatus.BAD_REQUEST, "Too many wrong passwords. Try again later.");
        }
        if (!passwords.matches(current == null ? "" : current, user.getPasswordHash())) {
            user.setFailedAttempts(user.getFailedAttempts() + 1);
            if (user.getFailedAttempts() >= maxFailedAttempts) {
                user.setLockedUntil(LocalDateTime.now().plus(lockout));
                user.setFailedAttempts(0);
                audit.record("ACCOUNT_LOCKED", "after " + maxFailedAttempts + " wrong current passwords", user.getId(), user.getEmail(), request);
            }
            users.save(user);
            audit.record("PASSWORD_CHANGE_FAILED", "wrong current password", user.getId(), user.getEmail(), request);
            throw new ApiException(HttpStatus.BAD_REQUEST, "Your current password is incorrect.");
        }
        if (passwords.matches(next == null ? "" : next, user.getPasswordHash())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Choose a password different from your current one.");
        }
        checkPassword(next, user.getEmail(), user.getFullName());
        for (String previous : history.recent(user.getId())) {
            if (passwords.matches(next, previous)) {
                throw new ApiException(HttpStatus.BAD_REQUEST,
                        "You used that password recently. Choose one you haven't used for your last "
                                + PasswordHistory.REMEMBERED + " passwords.");
            }
        }
        String replaced = user.getPasswordHash();
        user.setPasswordHash(passwords.encode(next));
        user.setMustChangePassword(false);
        user.setFailedAttempts(0);
        users.save(user);
        history.remember(user.getId(), replaced);
        audit.record("PASSWORD_CHANGED", "other sessions signed out", user.getId(), user.getEmail(), request);
        return user;
    }

    /** See {@link PasswordRules}: long enough, not common, not the person's email address. */
    static void checkPassword(String password, String email) {
        checkPassword(password, email, null);
    }

    /** See {@link PasswordRules}: long enough, not common, not the person's email address or name. */
    static void checkPassword(String password, String email, String fullName) {
        String problem = PasswordRules.problem(password, email, fullName);
        if (problem != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, problem);
        }
    }

    // ------------------------------------------------------------------ administration

    public List<Map<String, Object>> list() {
        Map<UUID, Clinic> byId = new java.util.HashMap<>();
        Map<UUID, List<String>> owned = new java.util.HashMap<>();
        clinics.findAll().forEach(c -> {
            byId.put(c.getId(), c);
            if (c.getOwnerUserId() != null) owned.computeIfAbsent(c.getOwnerUserId(), k -> new ArrayList<>()).add(c.getClinicName());
        });
        List<Map<String, Object>> out = new ArrayList<>();
        users.findAllByOrderByFullNameAsc().forEach(u -> {
            Map<String, Object> row = describe(u, byId.get(u.getClinicId()));
            if (u.getRole() == Role.DENTIST) row.put("ownedClinics", owned.getOrDefault(u.getId(), List.of()));
            out.add(row);
        });
        return out;
    }

    /**
     * The clinic a user of this role belongs to. Admins (SmileOS administrators) belong to none;
     * a Dentist may start without one and register their own; everyone else needs one.
     */
    private UUID clinicFor(Role role, String clinicCode) {
        String code = clinicCode == null ? "" : clinicCode.trim();
        // Admins work on every clinic; dentists own clinics (clinics.owner_user_id) instead.
        if (role == Role.ADMIN || role == Role.DENTIST) return null;
        if (code.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Choose the clinic this person works at.");
        }
        return clinics.findByClinicCode(code).map(Clinic::getId)
                .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "There is no clinic " + code + "."));
    }

    /** The clinic a user works on by default, or null: a dentist's first (connected) clinic; staff's own. */
    public Clinic clinicOf(AppUser user) {
        if (user.getRole() == Role.DENTIST) {
            List<Clinic> own = clinics.findByOwnerUserIdOrderByCreatedAtAsc(user.getId());
            return own.stream().filter(c -> Boolean.TRUE.equals(c.getIsActive())).findFirst()
                    .orElse(own.isEmpty() ? null : own.get(0));
        }
        return user.getClinicId() == null ? null : clinics.findById(user.getClinicId()).orElse(null);
    }

    /**
     * A dentist signs up themselves: name, email and password. They get the DENTIST role, own no
     * clinic yet, and register their clinics after signing in. The password is stored only as a
     * BCrypt hash; an email can have one account.
     */
    @Transactional
    public AppUser signUpDentist(String fullName, String email, String password, HttpServletRequest request) {
        String cleanEmail = email == null ? "" : email.trim();
        if (fullName == null || fullName.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Enter your name.");
        }
        if (fullName.trim().length() > 120) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Use at most 120 characters for your name.");
        }
        if (!cleanEmail.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || cleanEmail.length() > 254) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Enter a valid email address.");
        }
        if (users.findByEmail(cleanEmail).isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "An account with this email already exists. Sign in instead.");
        }
        checkPassword(password, cleanEmail, fullName);
        AppUser user = users.save(AppUser.builder()
                .email(cleanEmail)
                .fullName(fullName.trim())
                .role(Role.DENTIST)
                .passwordHash(passwords.encode(password))
                .active(true)
                .mustChangePassword(false)
                .build());
        audit.record("DENTIST_SIGNED_UP", cleanEmail, user.getId(), cleanEmail, request);
        return user;
    }

    @Transactional
    public Map<String, Object> create(String email, String fullName, String role, String password, String clinicCode,
                                      HttpServletRequest request) {
        String cleanEmail = email == null ? "" : email.trim();
        if (!cleanEmail.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Enter a valid email address.");
        }
        if (fullName == null || fullName.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Enter the person's name.");
        }
        if (users.findByEmail(cleanEmail).isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "A user with this email already exists.");
        }
        Role parsed = parseRole(role);
        UUID clinicId = clinicFor(parsed, clinicCode);
        checkPassword(password, cleanEmail, fullName);
        AppUser user = users.save(AppUser.builder()
                .clinicId(clinicId)
                .email(cleanEmail)
                .fullName(fullName.trim())
                .role(parsed)
                .passwordHash(passwords.encode(password))
                .active(true)
                .mustChangePassword(true)
                .build());
        audit.record("USER_CREATED", cleanEmail + " as " + parsed.label()
                + (clinicId == null ? "" : " at " + clinicCode.trim()), request);
        return describe(user, clinicOf(user));
    }

    @Transactional
    public Map<String, Object> update(UUID id, String fullName, String role, Boolean active, String clinicCode,
                                      HttpServletRequest request) {
        AppUser user = find(id);
        List<String> changes = new ArrayList<>();
        Role newRole = role == null ? user.getRole() : parseRole(role);
        boolean newActive = active == null ? user.isActive() : active;
        boolean removesAdmin = user.getRole() == Role.ADMIN && user.isActive() && (newRole != Role.ADMIN || !newActive);
        if (removesAdmin && users.countByRoleAndActiveTrue(Role.ADMIN) <= 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "There must always be at least one active Admin.");
        }
        if (id.equals(CurrentUser.id()) && !newActive) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "You can't deactivate your own account.");
        }
        if (fullName != null && !fullName.isBlank() && !fullName.trim().equals(user.getFullName())) {
            changes.add("name");
            user.setFullName(fullName.trim());
        }
        if (newRole != user.getRole()) {
            changes.add("role " + user.getRole().label() + " -> " + newRole.label());
            user.setRole(newRole);
        }
        if (newActive != user.isActive()) {
            changes.add(newActive ? "activated" : "deactivated");
            user.setActive(newActive);
        }
        // The clinic follows the role: Admins have none; others keep theirs unless a new one is chosen.
        UUID newClinic = newRole == Role.ADMIN ? null
                : clinicCode != null ? clinicFor(newRole, clinicCode)
                : user.getClinicId() != null || newRole == Role.DENTIST ? user.getClinicId() : clinicFor(newRole, "");
        if (!java.util.Objects.equals(newClinic, user.getClinicId())) {
            changes.add("clinic " + (newClinic == null ? "none" : clinicCode == null ? "" : clinicCode.trim()));
            user.setClinicId(newClinic);
        }
        users.save(user);
        if (!changes.isEmpty()) {
            audit.record("USER_UPDATED", user.getEmail() + ": " + String.join(", ", changes), request);
        }
        return describe(user, clinicOf(user));
    }

    @Transactional
    public Map<String, Object> resetPassword(UUID id, String password, HttpServletRequest request) {
        AppUser user = find(id);
        checkPassword(password, user.getEmail(), user.getFullName());
        String replaced = user.getPasswordHash();
        user.setPasswordHash(passwords.encode(password));
        user.setMustChangePassword(true);
        user.setFailedAttempts(0);
        user.setLockedUntil(null);
        users.save(user);
        history.remember(user.getId(), replaced);
        audit.record("PASSWORD_RESET", user.getEmail() + "; their sessions signed out", request);
        return describe(user, clinicOf(user));
    }

    public AppUser find(UUID id) {
        return users.findById(id).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "User not found."));
    }

    private static Role parseRole(String role) {
        try {
            Role parsed = Role.parse(role);
            if (parsed != null) return parsed;
        } catch (IllegalArgumentException ignored) {
            // fall through
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "Choose a role.");
    }

    public static Map<String, Object> describe(AppUser user, Clinic clinic) {
        Map<String, Object> out = describe(user);
        out.put("clinicCode", clinic == null ? null : clinic.getClinicCode());
        out.put("clinicName", clinic == null ? null : clinic.getClinicName());
        out.put("clinicConnected", clinic != null && Boolean.TRUE.equals(clinic.getIsActive()));
        return out;
    }

    public static Map<String, Object> describe(AppUser user) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", user.getId());
        out.put("email", user.getEmail());
        out.put("fullName", user.getFullName());
        out.put("role", user.getRole().name());
        out.put("roleLabel", user.getRole().label());
        out.put("active", user.isActive());
        out.put("mustChangePassword", user.isMustChangePassword());
        out.put("locked", user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now()));
        out.put("lastLoginAt", user.getLastLoginAt() == null ? null : user.getLastLoginAt().toString());
        return out;
    }
}
