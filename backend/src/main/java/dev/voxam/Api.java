package dev.voxam;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class Api {
    public record User(long id, String email, String name, String role, String avatarId, String photoVersion) {}
    private static final SecureRandom RANDOM = new SecureRandom();

    private Api() {}

    public static ResponseStatusException bad(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    public static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }

    public static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "This item is unavailable.");
    }

    public static User user(HttpServletRequest request, String... roles) {
        User user = (User) request.getAttribute("voxam.user");
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (roles.length > 0 && !List.of(roles).contains(user.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return user;
    }

    public static String token(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    public static String hash(String value) {
        return digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String field(Map<String, ?> body, String key, int max) {
        if (!(body.get(key) instanceof String value) || value.isBlank() || value.length() > max) {
            throw bad("Enter a valid " + key + ".");
        }
        return value.strip();
    }

    public static int number(Map<String, ?> body, String key, int min, int max) {
        Object value = body.get(key);
        if (!(value instanceof Integer number) || number < min || number > max) {
            throw bad(key + " must be an integer between " + min + " and " + max + ".");
        }
        return number;
    }
}
