package dev.voxam.exam;

import dev.voxam.materials.Materials;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import static dev.voxam.Api.*;

@RestController
@RequestMapping("/api/turns")
public class ExamAudio {
    private static final Logger LOG = LoggerFactory.getLogger(ExamAudio.class);
    private static final MediaType WAV = MediaType.parseMediaType("audio/wav");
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
            join classroom c on c.id=e.class_id
            where t.id=? and a.student_id=? and c.deleted_at is null and t.question_audio_key is not null
            """).params(id,who.id()).query(String.class).optional().orElseThrow(() -> missing());
        return wav(read(key));
    }

    @GetMapping("/{id}/answer-audio")
    ResponseEntity<StreamingResponseBody> continuous(@PathVariable long id,HttpServletRequest request) throws IOException {
        var who = user(request,"STUDENT","TEACHER");
        var turn = db.sql("""
            select t.answer_audio_key from turn t join attempt a on a.id=t.attempt_id
            join evaluation e on e.id=a.evaluation_id join classroom c on c.id=e.class_id
            where t.id=:turn and c.deleted_at is null and (
              (:teacher and c.teacher_id=:viewer and a.state in ('EVALUATED','FINALIZED','INTERRUPTED'))
              or (not :teacher and a.student_id=:viewer and exists (
                  select 1 from membership m where m.class_id=c.id and m.student_id=:viewer)))
            """).param("turn",id).param("teacher",who.role().equals("TEACHER")).param("viewer",who.id())
            .query().listOfRows().stream().findFirst().orElseThrow(() -> missing());
        if (turn.get("answer_audio_key") instanceof String key) {
            Path file = files.path(key);
            long size = Files.size(file);
            String range = request.getHeader(HttpHeaders.RANGE);
            if (range == null) {
                return ResponseEntity.ok().contentType(WAV).contentLength(size)
                    .header(HttpHeaders.ACCEPT_RANGES,"bytes").body(output -> Files.copy(file,output));
            }
            try {
                var ranges = HttpRange.parseRanges(range);
                if (ranges.size() != 1) throw new IllegalArgumentException();
                long start = ranges.getFirst().getRangeStart(size);
                long end = ranges.getFirst().getRangeEnd(size);
                if (start >= size || end < start) throw new IllegalArgumentException();
                return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT).contentType(WAV).contentLength(end-start+1)
                    .header(HttpHeaders.ACCEPT_RANGES,"bytes")
                    .header(HttpHeaders.CONTENT_RANGE,"bytes "+start+"-"+end+"/"+size)
                    .body(output -> {
                        try (var input = Files.newInputStream(file)) {
                            input.skipNBytes(start);
                            byte[] buffer = new byte[8192];
                            for (long left = end-start+1; left > 0;) {
                                int count = input.read(buffer,0,(int)Math.min(left,buffer.length));
                                if (count < 0) throw new java.io.EOFException();
                                output.write(buffer,0,count);
                                left -= count;
                            }
                        }
                    });
            } catch (IllegalArgumentException e) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header(HttpHeaders.CONTENT_RANGE,"bytes */"+size).build();
            }
        }
        // Drafts and recordings saved before consolidation use the same continuous WAV format.
        var parts = parts(id);
        if (parts.isEmpty()) throw missing();
        byte[] header = header(parts);
        long length = Integer.toUnsignedLong(ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(40)) + 44;
        StreamingResponseBody response = output -> writeWave(output,parts,header);
        return ResponseEntity.ok().contentType(WAV).contentLength(length).body(response);
    }

    record Recording(String key, long durationMs) {}

    Recording consolidate(long turn) throws IOException {
        var parts = parts(turn);
        if (parts.isEmpty()) return null;
        String key = token(20);
        afterTransaction(List.of(key),TransactionSynchronization.STATUS_ROLLED_BACK);
        byte[] header = header(parts);
        try (var output = Files.newOutputStream(files.path(key),StandardOpenOption.CREATE_NEW)) {
            writeWave(output,parts,header);
        }
        discardParts(turn);
        long bytes = Integer.toUnsignedLong(ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(40));
        return new Recording(key,bytes*1000/32000);
    }

    void discardParts(long turn) {
        var parts = parts(turn);
        db.sql("delete from audio_part where turn_id=?").param(turn).update();
        afterTransaction(parts,TransactionSynchronization.STATUS_COMMITTED);
    }

    private void afterTransaction(List<String> keys,int expected) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != expected) return;
                for (String key : keys) {
                    try { delete(key); }
                    catch (IOException e) { LOG.warn("Unable to clean up a recording fragment",e); }
                }
            }
        });
    }

    private List<String> parts(long turn) {
        return db.sql("select storage_key from audio_part where turn_id=? order by sequence")
            .param(turn).query(String.class).list();
    }

    private byte[] header(List<String> parts) throws IOException {
        long size = 0;
        for (String key : parts) size += Files.size(files.path(key)) - 44;
        try (var first = Files.newInputStream(files.path(parts.getFirst()))) {
            return wavHeader(first.readNBytes(44),Math.toIntExact(size));
        }
    }

    private void writeWave(java.io.OutputStream output,List<String> parts,byte[] header) throws IOException {
        output.write(header);
        for (String key : parts) {
            try (var input = Files.newInputStream(files.path(key))) {
                input.skipNBytes(44);
                input.transferTo(output);
            }
        }
    }

    static byte[] wavHeader(byte[] template,int size) {
        byte[] header = Arrays.copyOf(template,44);
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(4,36+size).putInt(40,size);
        return header;
    }

    private ResponseEntity<byte[]> wav(byte[] bytes) {
        return ResponseEntity.ok().contentType(WAV).body(bytes);
    }
}
