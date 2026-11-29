package dev.voxam.exam;

import dev.voxam.materials.Materials;
import dev.voxam.providers.*;
import org.slf4j.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.util.*;

@Service
class ExamWorker {
    private static final Logger LOG = LoggerFactory.getLogger(ExamWorker.class);
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final Exam exam;
    private final ExamAudio audio;
    private final Materials materials;
    private final LanguageModel llm;
    private final SpeechToText stt;
    private final TextToSpeech tts;

    ExamWorker(JdbcClient db,TransactionTemplate tx,Exam exam,ExamAudio audio,Materials materials,
               LanguageModel llm,SpeechToText stt,TextToSpeech tts) {
        this.db=db;
        this.tx=tx;
        this.exam=exam;
        this.audio=audio;
        this.materials=materials;
        this.llm=llm;
        this.stt=stt;
        this.tts=tts;
    }

    @Scheduled(fixedDelay=400,scheduler="examScheduler")
    void work() {
        var candidate = db.sql("""
            select a.id as attempt_id,t.*,c.label,c.description,c.points as max_points,a.voice
            from attempt a join lateral
              (select * from turn where attempt_id=a.id order by position desc limit 1) t on true
            join criterion c on c.id=t.criterion_id
            where a.state in ('IN_PROGRESS','EXTENDED','CLOSING') and not a.stalled
              and (a.retry_at is null or a.retry_at<=?)
              and t.status in ('QUESTION','TTS','TRANSLATE','TRANSCRIBE','GRADE','SCORED')
            order by a.id limit 1
            """).param(Exam.now()).query().listOfRows().stream().findFirst();
        if (candidate.isEmpty()) return;
        var turn = candidate.get();
        long attempt = (Long)turn.get("attempt_id");
        long id = (Long)turn.get("id");
        String stage = (String)turn.get("status");
        try {
            Runnable publish = switch (stage) {
                case "QUESTION" -> question(attempt,id,turn);
                case "TRANSLATE" -> translated(id,turn);
                case "TTS" -> spoken(id,turn);
                case "TRANSCRIBE" -> transcript(id);
                case "GRADE" -> grade(attempt,id,turn);
                case "SCORED" -> () -> {};
                default -> throw new IllegalStateException("Unexpected work stage");
            };
            tx.executeWithoutResult(status -> {
                var row = exam.locked(attempt);
                var latest = exam.latest(row);
                if (!Objects.equals(latest.get("id"),id) || !Objects.equals(latest.get("status"),stage)) return;
                publish.run();
                db.sql("update attempt set retry_at=null,stalled=false where id=?").param(attempt).update();
                if (stage.equals("GRADE") || stage.equals("SCORED")) {
                    if (Set.of("IN_PROGRESS","EXTENDED","CLOSING").contains(row.get("state"))) exam.advance(row);
                }
            });
        } catch (Exception e) {
            LOG.warn("exam_work_failed attempt={} turn={} stage={} type={}",attempt,id,stage,e.getClass().getSimpleName());
            tx.executeWithoutResult(status -> {
                var row = exam.locked(attempt);
                if (!Objects.equals(exam.latest(row).get("status"),stage)) return;
                if (stage.equals("TTS")) {
                    db.sql("update turn set status='READY',audio_fallback=true where id=?").param(id).update();
                } else if (row.get("retry_at") == null) {
                    db.sql("update attempt set retry_at=? where id=?").params(Exam.now()+2500,attempt).update();
                } else {
                    db.sql("update attempt set stalled=true where id=?").param(attempt).update();
                }
            });
        }
    }

    private Runnable question(long attempt,long id,Map<String,Object> turn) throws IOException {
        String criterion = criterion(turn);
        String context = context(attempt,criterion);
        var past = db.sql("""
            select question,transcript from turn where attempt_id=? and status='SCORED'
            order by position desc limit 4
            """).param(attempt).query().listOfRows().reversed();
        var history = new StringBuilder();
        for (var previous : past) {
            history.append("\nQuestion: ").append(prefix(Objects.toString(previous.get("question"),""),600))
                .append("\nAnswer: ").append(prefix(Objects.toString(previous.get("transcript"),""),700));
        }
        String question = llm.question(context,criterion,history.toString(),(Integer)turn.get("difficulty"),
            (String)turn.get("language"));
        String after = Boolean.TRUE.equals(turn.get("voice")) ? "TTS" : "READY";
        return () -> db.sql("update turn set question=?,status=? where id=?").params(question,after,id).update();
    }

    private Runnable translated(long id,Map<String,Object> turn) {
        String language = (String)turn.get("target_language");
        String text = llm.translate((String)turn.get("question"),language);
        String after = Boolean.TRUE.equals(turn.get("voice")) ? "TTS" : "READY";
        return () -> {
            String previous = (String)turn.get("question_audio_key");
            if (previous != null) {
                try {
                    audio.delete(previous);
                } catch (IOException e) {
                    LOG.warn("question_audio_cleanup_failed turn={}",id);
                }
            }
            db.sql("""
                update turn set question=?,language=?,status=?,target_language=null,question_audio_key=null,audio_fallback=false
                where id=?
                """).params(text,language,after,id).update();
        };
    }

    private Runnable spoken(long id,Map<String,Object> turn) {
        byte[] bytes = tts.synthesize((String)turn.get("question"),(String)turn.get("language"));
        return () -> {
            String key = bytes.length == 0 ? null : audio.store(bytes);
            db.sql("update turn set question_audio_key=?,status='READY' where id=?").params(key,id).update();
        };
    }

    private Runnable transcript(long id) {
        var rows = db.sql("select * from audio_part where turn_id=? order by sequence").param(id).query().listOfRows();
        var parts = new ArrayList<String>();
        var buffers = new ArrayList<byte[]>();
        int size = 0;
        var sequences = new ArrayList<Integer>();
        for (var part : rows) {
            if (part.get("transcript") instanceof String saved) {
                if (!buffers.isEmpty()) throw new IllegalStateException("Out-of-order transcript");
                parts.add(saved);
                continue;
            }
            byte[] wav = audio.read((String)part.get("storage_key"));
            if (size + wav.length - 44 > 640_000) {
                parts.add(transcribeBatch(id,buffers,sequences,size));
                buffers.clear();
                sequences.clear();
                size = 0;
            }
            buffers.add(wav);
            sequences.add((Integer)part.get("sequence"));
            size += wav.length - 44;
        }
        if (!buffers.isEmpty()) parts.add(transcribeBatch(id,buffers,sequences,size));
        String text = String.join(" ",parts).strip();
        return () -> db.sql("update turn set transcript=?,status='GRADE' where id=?").params(text,id).update();
    }

    private String transcribeBatch(long id,List<byte[]> buffers,List<Integer> sequences,int size) {
        var merged = java.nio.ByteBuffer.allocate(44+size).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        merged.put(buffers.getFirst(),0,44);
        merged.putInt(4,36+size);
        merged.putInt(40,size);
        for (byte[] wav : buffers) merged.put(wav,44,wav.length-44);
        String text = stt.transcribe(merged.array());
        tx.executeWithoutResult(status -> {
            for (int i=0; i<sequences.size(); i++) {
                db.sql("update audio_part set transcript=? where turn_id=? and sequence=? and transcript is null")
                    .params(i==0 ? text : "",id,sequences.get(i)).update();
            }
        });
        return text;
    }

    private Runnable grade(long attempt,long id,Map<String,Object> turn) throws IOException {
        String criterion = criterion(turn);
        String transcript = (String)turn.get("transcript");
        var award = transcript.isBlank()
            ? new LanguageModel.Award(0,"No intelligible answer was transcribed.",true)
            : llm.grade(criterion,(Integer)turn.get("max_points"),(String)turn.get("question"),
                prefix(transcript,7500),context(attempt,criterion));
        return () -> {
            db.sql("insert into evidence(turn_id,points,justification) values (?,?,?) on conflict do nothing")
                .params(id,award.points(),award.justification()).update();
            db.sql("update turn set uncertainty=?,status='SCORED' where id=?").params(award.uncertain(),id).update();
        };
    }

    private String context(long attempt,String topic) throws IOException {
        var sources = db.sql("""
            select m.* from attempt_source s join material m on m.id=s.material_id where s.attempt_id=? order by m.kind
            """).param(attempt).query().listOfRows();
        StringBuilder context = new StringBuilder();
        for (var source : sources) {
            context.append(source.get("kind")).append(' ').append(source.get("id")).append('\n')
                .append(materials.context(source,9000/sources.size(),topic)).append("\n\n");
        }
        return context.toString();
    }

    private static String criterion(Map<String,Object> turn) {
        return turn.get("label") + "\n" + turn.get("description");
    }

    private static String prefix(String value,int limit) {
        return value.substring(0,Math.min(value.length(),limit));
    }

    @Scheduled(fixedDelay=86_400_000,scheduler="examScheduler")
    void purgeAudio() {
        var items = db.sql("""
            select p.turn_id,p.sequence,p.storage_key from audio_part p join turn t on t.id=p.turn_id
            join attempt a on a.id=t.attempt_id
            where a.state in ('EVALUATED','FINALIZED','INTERRUPTED')
              and a.updated_at < now()-interval '30 days'
            """).query().listOfRows();
        for (var item : items) {
            try {
                audio.delete((String)item.get("storage_key"));
                db.sql("delete from audio_part where turn_id=? and sequence=?").params(item.get("turn_id"),item.get("sequence")).update();
            } catch (IOException e) {
                LOG.warn("audio_purge_failed turn={}",item.get("turn_id"));
            }
        }
        var questions = db.sql("""
            select t.id,t.question_audio_key from turn t join attempt a on a.id=t.attempt_id
            where a.state in ('EVALUATED','FINALIZED','INTERRUPTED') and a.updated_at < now()-interval '30 days'
              and t.question_audio_key is not null
            """).query().listOfRows();
        for (var item : questions) {
            try {
                audio.delete((String)item.get("question_audio_key"));
                db.sql("update turn set question_audio_key=null where id=?").param(item.get("id")).update();
            } catch (IOException e) {
                LOG.warn("question_audio_purge_failed turn={}",item.get("id"));
            }
        }
    }
}
