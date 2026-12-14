package com.clinic.opendental.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** What a new password must be: long enough, not too long for BCrypt, not common, not the person's own details. */
class PasswordRulesTest {

    private static String problem(String password) {
        return PasswordRules.problem(password, "jane.doe@clinic.com", "Jane Doe");
    }

    @Test
    void goodPasswordsPass() {
        assertThat(problem("Blue-kettle-river-7")).isNull();
        assertThat(problem("correct horse battery 42")).isNull();
        assertThat(problem("Smile-Clinic-2026")).isNull(); // two words together are fine
    }

    @Test
    void lengthLettersAndNumbers() {
        assertThat(problem("Short-pw-1")).contains("at least 12");
        assertThat(problem("a1".repeat(33))).contains("at most 64");
        assertThat(problem("é1".repeat(37))).contains("at most 64"); // 74 characters, over BCrypt's 72 bytes
        assertThat(problem("only-letters-here")).contains("letters and numbers");
        assertThat(problem("123456789012345")).contains("letters and numbers");
    }

    @Test
    void commonAndGuessablePasswordsAreRefused() {
        assertThat(problem("Password1234")).contains("too common");
        assertThat(problem("P@ssword-2026!")).isNull(); // "pssword" is not the word itself
        assertThat(problem("Welcome2026!!")).contains("too common");
        assertThat(problem("Smileos12345")).contains("too common");
        assertThat(problem("qwerty123456")).contains("too common");
        assertThat(problem("abc123456789")).contains("too common");
        assertThat(problem("aaaa11111111")).contains("different characters");
    }

    @Test
    void theirOwnEmailOrNameIsRefused() {
        assertThat(problem("Jane.doe-1984x")).contains("email");
        assertThat(PasswordRules.problem("Sharma-family-84", "ps@clinic.com", "Priya Sharma")).contains("name");
        assertThat(problem("Doe-family-1984x")).isNull(); // name parts under 4 letters are too common to check
        assertThat(PasswordRules.problem("Jane-family-1984", "jd@clinic.com", "Jane Doe")).contains("name");
    }

    @Test
    void sequences() {
        assertThat(PasswordRules.isSequence("abcdef123456")).isTrue();
        assertThat(PasswordRules.isSequence("987654321cba")).isTrue();
        assertThat(PasswordRules.isSequence("bluekettle7")).isFalse();
    }
}
