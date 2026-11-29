package dev.voxam.identity;

import dev.voxam.Api.User;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static dev.voxam.Api.*;

@RestController
@RequestMapping("/api")
public class Identity implements WebMvcConfigurer {
    private final JdbcClient db;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final Map<String, Long> lastSignIn = new ConcurrentHashMap<>();
    private final String dummy = passwords.encode(token(16));

    public Identity(JdbcClient db) {
        this.db = db;
    }

    @Bean
    ApplicationRunner bootstrap(@Value("${VOXAM_ADMIN_EMAIL:}") String email,
                                @Value("${VOXAM_ADMIN_PASSWORD:}") String password) {
        return args -> {
            if (!email.isBlank() && db.sql("select count(*) from account").query(Integer.class).single() == 0) {
                validatePassword(password);
                db.sql("insert into account(email,name,role,password_hash) values (?, 'College admin', 'ADMIN', ?)")
                    .params(email(email), passwords.encode(password)).update();
            }
        };
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                response.setHeader("Cache-Control", "no-store");
                var session = request.getSession(false);
                if (session != null && session.getAttribute("account") instanceof Long account) {
                    db.sql("select id,email,name,role,avatar_id,photo_key as photo_version from account where id=? and auth_version=? and active and password_hash is not null")
                        .params(account, session.getAttribute("auth_version")).query(User.class).optional().ifPresent(value -> request.setAttribute("voxam.user", value));
                }
                if (!Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod())) {
                    String expected = session == null ? null : (String) session.getAttribute("csrf");
                    String supplied = request.getHeader("X-CSRF-Token");
                    if (expected == null || supplied == null || !MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
                        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Reload to refresh your session.");
                    }
                }
                return true;
            }
        }).addPathPatterns("/api/**");
    }

    @GetMapping("/session")
    Map<String, Object> session(HttpServletRequest request) {
        var session = request.getSession();
        if (session.getAttribute("csrf") == null) session.setAttribute("csrf", token(24));
        var result = new HashMap<String, Object>();
        result.put("csrf", session.getAttribute("csrf"));
        result.put("user", request.getAttribute("voxam.user"));
        return result;
    }

    @PostMapping("/auth/login")
    Map<String, Object> login(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        String email = email(field(body, "email", 254));
        long now = System.currentTimeMillis();
        lastSignIn.entrySet().removeIf(entry -> now - entry.getValue() > 10_000);
        Long previous = lastSignIn.put(email, now);
        if (previous != null && now - previous < 1000) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Try again in a moment.");
        }
        var account = db.sql("select id,password_hash,auth_version from account where email=? and active and password_hash is not null")
            .param(email).query().listOfRows().stream().findFirst();
        String password = password(body);
        if (!passwords.matches(password, account.map(row -> (String) row.get("password_hash")).orElse(dummy))
            || account.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Check your email and password.");
        }
        request.changeSessionId();
        request.getSession().setAttribute("account", account.get().get("id"));
        request.getSession().setAttribute("auth_version", account.get().get("auth_version"));
        request.getSession().setAttribute("csrf", token(24));
        return Map.of("ok", true);
    }

    @PostMapping("/auth/logout")
    void logout(HttpServletRequest request) {
        request.getSession().invalidate();
    }

    @PostMapping("/auth/activate")
    void activate(@RequestBody Map<String, Object> body) {
        String password = password(body);
        validatePassword(password);
        int updated = db.sql("""
            update account set password_hash=?, activation_hash=null, activation_until=null
            where email=? and active and activation_hash=? and activation_until>now()
            """).params(passwords.encode(password), email(field(body, "email", 254)),
            hash(field(body, "code", 100).toLowerCase(Locale.ROOT))).update();
        if (updated != 1) throw bad("The activation code is invalid or expired.");
    }

    @GetMapping("/admin/accounts")
    List<Map<String, Object>> accounts(HttpServletRequest request) {
        user(request, "ADMIN");
        return db.sql("select id,email,name,role,avatar_id,photo_key as photo_version,active,password_hash is not null as activated from account order by name")
            .query().listOfRows();
    }

    @PostMapping("/admin/accounts")
    Map<String, String> approve(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        user(request, "ADMIN");
        String role = field(body, "role", 10);
        if (!Set.of("STUDENT", "TEACHER").contains(role)) throw bad("Choose a teacher or student account.");
        String code = token(12);
        if (db.sql("""
            insert into account(email,name,role,activation_hash,activation_until)
            values (?,?,?,?,now()+interval '24 hours') on conflict(email) do nothing
            """).params(email(field(body, "email", 254)), field(body, "name", 120), role, hash(code)).update() == 0) {
            throw conflict("This email already has an account.");
        }
        return Map.of("code", code);
    }

    @PostMapping("/admin/accounts/{id}/reset")
    @Transactional
    Map<String, String> reset(@PathVariable long id, HttpServletRequest request) {
        user(request, "ADMIN");
        String code = token(12);
        if (db.sql("""
            update account set password_hash=null,auth_version=auth_version+1,activation_hash=?,activation_until=now()+interval '24 hours'
            where id=? and role <> 'ADMIN' and active
            """).params(hash(code), id).update() == 0) throw missing();
        return Map.of("code", code);
    }

    @PatchMapping("/admin/accounts/{id}")
    void changeStatus(@PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest request) {
        user(request, "ADMIN");
        if (!(body.get("active") instanceof Boolean active)) throw bad("Provide an account status.");
        if (db.sql("update account set active=?,auth_version=auth_version+1,activation_hash=null,activation_until=null where id=? and role<>'ADMIN'")
            .params(active, id).update() == 0) throw missing();
    }

    private static String email(String value) {
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+") || normalized.length() > 254) throw bad("Enter a valid email.");
        return normalized;
    }

    private static String password(Map<String, Object> body) {
        if (!(body.get("password") instanceof String value) || value.isEmpty()
            || value.getBytes(StandardCharsets.UTF_8).length > 72) throw bad("Enter a password of up to 72 bytes.");
        return value;
    }

    private static void validatePassword(String value) {
        if (value.length() < 12 || value.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw bad("Use at least 12 characters and at most 72 bytes for your password.");
        }
    }
}
