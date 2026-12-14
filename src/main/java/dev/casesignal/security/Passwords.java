package dev.casesignal.security;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * PBKDF2-HMAC-SHA256 with a per-user random salt and a versioned work factor. New hashes use
 * {@link #ITERATIONS}; stored hashes down to {@link #MIN_ITERATIONS} (an earlier policy) still
 * verify and are upgraded on the next successful login ({@link #needsRehash}). Anything below the
 * minimum or above {@link #MAX_ITERATIONS} never verifies.
 */
public final class Passwords {
    public static final int ITERATIONS = 600_000;
    public static final int MIN_ITERATIONS = 310_000;
    public static final int MAX_ITERATIONS = 2_000_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private Passwords() { }
    public record Hash(String salt, String digest, int iterations) { }

    public static Hash hash(String password) {
        return hash(password, ITERATIONS);
    }

    /** Hash with an explicit work factor inside the accepted range (tests and migrations). */
    static Hash hash(String password, int iterations) {
        validate(password);
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) throw new IllegalArgumentException("Unsupported work factor");
        byte[] salt = new byte[24]; RANDOM.nextBytes(salt);
        return new Hash(Base64.getEncoder().encodeToString(salt),
                Base64.getEncoder().encodeToString(derive(password, salt, iterations)), iterations);
    }

    public static boolean verify(String password, Hash stored) {
        if (password == null || password.length() > 128 || stored == null
                || stored.iterations() < MIN_ITERATIONS || stored.iterations() > MAX_ITERATIONS) return false;
        try {
            byte[] actual = derive(password, Base64.getDecoder().decode(stored.salt()), stored.iterations());
            return MessageDigest.isEqual(actual, Base64.getDecoder().decode(stored.digest()));
        } catch (IllegalArgumentException | NullPointerException invalid) { return false; }
    }

    /** True when a verified hash uses less than the current work factor. */
    public static boolean needsRehash(Hash stored) {
        return stored.iterations() < ITERATIONS;
    }

    public static void validate(String password) {
        if (password == null || password.length() < 12 || password.length() > 128) {
            throw new IllegalArgumentException("Passwords must contain 12 to 128 characters");
        }
    }
    private static byte[] derive(String password, byte[] salt, int iterations) {
        char[] chars = password.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(chars, salt, iterations, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch (GeneralSecurityException error) { throw new IllegalStateException("Password hashing is unavailable", error); }
        finally { spec.clearPassword(); Arrays.fill(chars, '\0'); }
    }
    public static String token() {
        byte[] bytes = new byte[32]; RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    public static String digest(String value) {
        try { return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }
}
