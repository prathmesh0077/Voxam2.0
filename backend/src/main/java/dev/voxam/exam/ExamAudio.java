package dev.voxam.exam;

import dev.voxam.materials.Materials;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import static dev.voxam.Api.*;

@RestController
@RequestMapping("/api/turns")
public class ExamAudio {
    private final Materials files;
    private final JdbcClient db;

    public ExamAudio(Materials files,JdbcClient db) {
        this.files = files;
        this.db = db;
    }

    void validate(byte[] wav) {
        if (wav.length <= 44 || wav.length > 640_044 || wav.length % 2 != 0) throw bad("Invalid audio size.");
        var b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(0) != 0x46464952 || b.getInt(8) != 0x45564157 || b.getInt(12) != 0x20746d66
            || b.getInt(36) != 0x61746164 || b.getInt(16) != 16 || b.getShort(20) != 1
            || b.getShort(22) != 1 || b.getInt(24) != 16000 || b.getShort(34) != 16
            || b.getInt(4) != wav.length - 8 || b.getInt(40) != wav.length - 44) throw bad("Invalid WAV recording.");
    }

    String store(byte[] bytes) {
        String key = token(20);
        try {
            Files.write(files.path(key),bytes,StandardOpenOption.CREATE_NEW);
            return key;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    byte[] read(String key) {
        try {
            return Files.readAllBytes(files.path(key));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    void delete(String key) throws IOException {
        Files.deleteIfExists(files.path(key));
    }

    @GetMapping("/{id}/question-audio")
    ResponseEntity<byte[]> question(@PathVariable long id,HttpServletRequest request) {
        var who = user(request,"STUDENT");
        String key = db.sql("""
            select t.question_audio_key from turn t join attempt a on a.id=t.attempt_id
            join evaluation e on e.id=a.evaluation_id join membership m on m.class_id=e.class_id and m.student_id=a.student_id
            where t.id=? and a.student_id=? and t.question_audio_key is not null
            """).params(id,who.id()).query(String.class).optional().orElseThrow(() -> missing());
        return wav(read(key));
    }

    @GetMapping("/{id}/audio/{sequence}")
    ResponseEntity<byte[]> answer(@PathVariable long id,@PathVariable int sequence,HttpServletRequest request) {
        var who = user(request,"TEACHER");
        String key = db.sql("""
            select p.storage_key from audio_part p join turn t on t.id=p.turn_id
            join attempt a on a.id=t.attempt_id join evaluation e on e.id=a.evaluation_id
            join classroom c on c.id=e.class_id where t.id=? and p.sequence=? and c.teacher_id=?
              and a.state in ('EVALUATED','FINALIZED','INTERRUPTED')
            """).params(id,sequence,who.id()).query(String.class).optional().orElseThrow(() -> missing());
        return wav(read(key));
    }

    private ResponseEntity<byte[]> wav(byte[] bytes) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("audio/wav")).body(bytes);
    }
}
