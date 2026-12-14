package com.clinic.opendental.security;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * What a new password must be (HIPAA §164.308(a)(5)(ii)(D), password management; rules after
 * NIST SP 800-63B): long enough, not too long for BCrypt, not common or easy to guess, and not
 * built from the person's own email or name. No forced periodic changes, which NIST advises
 * against; a password is changed when it may be known to someone else.
 */
public final class PasswordRules {

    static final int MIN_LENGTH = 12;
    /** BCrypt ignores everything after 72 bytes, so two long passwords could match each other. */
    static final int MAX_LENGTH = 64;
    private static final int MAX_BYTES = 72;

    /**
     * Words that, padded with digits or symbols, make the passwords people try first
     * ("Password1234", "Welcome2026!", "Smileos12345").
     */
    private static final Set<String> COMMON_WORDS = Set.of(
            "password", "passw", "pass", "passwd", "welcome", "letmein", "admin", "administrator", "root", "user",
            "login", "test", "testing", "guest", "default", "changeme", "temp", "temporary", "secret", "master",
            "qwerty", "qwertyuiop", "asdf", "asdfgh", "asdfghjkl", "zxcvbn", "zxcvbnm", "abc", "abcd", "abcdef",
            "abcdefgh", "iloveyou", "monkey", "dragon", "football", "baseball", "soccer", "sunshine", "princess",
            "shadow", "superman", "batman", "hello", "freedom", "whatever", "trustno", "starwars", "computer",
            "michael", "jordan", "summer", "winter", "spring", "autumn", "fall", "january", "february", "march",
            "april", "may", "june", "july", "august", "september", "october", "november", "december",
            "monday", "friday", "dental", "dentist", "dentistry", "smile", "smiles", "smileos", "opendental",
            "clinic", "doctor", "patient", "teeth", "tooth", "office", "company", "india", "america", "london");

    private PasswordRules() {
    }

    /** Why {@code password} can't be used, in words for the person choosing it; null when it is fine. */
    public static String problem(String password, String email, String fullName) {
        if (password == null || password.length() < MIN_LENGTH) {
            return "Use at least " + MIN_LENGTH + " characters.";
        }
        if (password.length() > MAX_LENGTH || password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            return "Use at most " + MAX_LENGTH + " characters.";
        }
        if (!password.matches(".*\\p{L}.*") || !password.matches(".*\\d.*")) {
            return "Use both letters and numbers.";
        }
        String lower = password.toLowerCase(Locale.ROOT);
        String local = email == null ? "" : email.split("@")[0].toLowerCase(Locale.ROOT);
        if (local.length() >= 4 && lower.contains(local)) {
            return "Don't use your email address in the password.";
        }
        if (fullName != null) {
            for (String part : fullName.toLowerCase(Locale.ROOT).split("[^\\p{L}]+")) {
                if (part.length() >= 4 && lower.contains(part)) {
                    return "Don't use your name in the password.";
                }
            }
        }
        if (password.chars().distinct().count() < 5) {
            return "Use more different characters; repeated ones are easy to guess.";
        }
        String letters = lower.replaceAll("[^\\p{L}]", "");
        if (COMMON_WORDS.contains(letters) || isSequence(lower.replaceAll("[^\\p{L}\\d]", ""))) {
            return "That password is too common and easy to guess. Try a few unrelated words with a number.";
        }
        return null;
    }

    /** "abcdefgh1234", "123456789abc": made only of runs like abc / 123 / 987. */
    static boolean isSequence(String text) {
        if (text.length() < 3) return false;
        int steps = 0;
        for (int i = 1; i < text.length(); i++) {
            int diff = text.charAt(i) - text.charAt(i - 1);
            if (diff == 1 || diff == -1 || diff == 0) steps++;
        }
        // nearly every neighbour is the next / previous / same character
        return steps >= text.length() - 2;
    }
}
