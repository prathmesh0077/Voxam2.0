package dev.voxam.identity;

import dev.voxam.Api.User;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.*;
import java.util.Set;

import static dev.voxam.Api.*;

@RestController
@RequestMapping("/api")
public class Profile {
    private static final Logger LOG = LoggerFactory.getLogger(Profile.class);
    private static final Set<String> AVATARS = Set.of("fern", "sunbird", "orca", "fox", "moth", "frog");
    private final JdbcClient db;
    private final Path photos;

    public Profile(JdbcClient db, @Value("${VOXAM_DATA_DIR:.voxam}") String dataDirectory) {
        this.db = db;
        this.photos = Path.of(dataDirectory).toAbsolutePath().resolve("profile-photos");
    }

    @PutMapping(value="/profile", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @Transactional(rollbackFor=IOException.class)
    User update(@RequestParam String choice, @RequestParam(required=false) String avatarId,
                @RequestParam(required=false) MultipartFile photo, HttpServletRequest request) throws IOException {
        var account = user(request, "STUDENT", "TEACHER");
        if (!switch (choice) {
            case "initial" -> avatarId == null && photo == null;
            case "illustration" -> avatarId != null && AVATARS.contains(avatarId) && photo == null;
            case "photo" -> avatarId == null && photo != null;
            default -> false;
        }) throw bad("Choose an initial, an illustration, or a photo.");

        byte[] image = photo == null ? null : ProfilePhoto.normalize(photo);
        String previous = db.sql("select photo_key from account where id=? for update")
            .param(account.id()).query().singleRow().get("photo_key") instanceof String key ? key : null;
        String replacement = image == null ? null : token(20);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) delete(previous);
                if (status == STATUS_ROLLED_BACK) delete(replacement);
            }
        });
        if (replacement != null) {
            Files.createDirectories(photos);
            Files.write(path(replacement),image,StandardOpenOption.CREATE_NEW);
        }
        return db.sql("""
            update account set avatar_id=:avatar,photo_key=:photo where id=:id
            returning id,email,name,role,avatar_id,photo_key as photo_version
            """).param("avatar",avatarId).param("photo",replacement).param("id",account.id())
            .query(User.class).single();
    }

    @GetMapping("/profiles/{id}/photo")
    ResponseEntity<FileSystemResource> photo(@PathVariable long id,HttpServletRequest request) {
        var viewer = user(request);
        String key = db.sql("""
            select a.photo_key from account a
            where a.id=:id and a.photo_key is not null and (
                a.id=:viewer or :admin or
                exists (select 1 from classroom c join membership m on m.class_id=c.id
                        where c.deleted_at is null and ((c.teacher_id=a.id and m.student_id=:viewer)
                           or (c.teacher_id=:viewer and m.student_id=a.id))) or
                exists (select 1 from attempt v join evaluation e on e.id=v.evaluation_id
                        join classroom c on c.id=e.class_id
                        where v.student_id=a.id and c.teacher_id=:viewer and c.deleted_at is null) or
                exists (select 1 from mark_revision r join attempt v on v.id=r.attempt_id
                        join evaluation e on e.id=v.evaluation_id join classroom c on c.id=e.class_id
                        where r.teacher_id=a.id and c.teacher_id=:viewer and c.deleted_at is null))
            """).param("id",id).param("viewer",viewer.id()).param("admin",viewer.role().equals("ADMIN"))
            .query(String.class).optional().orElseThrow(() -> missing());
        var file = new FileSystemResource(path(key));
        if (!file.isReadable()) throw missing();
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).header("X-Content-Type-Options","nosniff").body(file);
    }

    private Path path(String key) {
        return photos.resolve(key + ".png");
    }

    private void delete(String key) {
        if (key == null) return;
        try {
            Files.deleteIfExists(path(key));
        } catch (IOException e) {
            LOG.warn("Unable to clean up a replaced profile photo", e);
        }
    }
}
