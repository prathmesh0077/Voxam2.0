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
            select a.id as attempt_id,t.*,c.label,c.description,c.points as max_points,a.voice,a.live_interview
            from attempt a join lateral
              (select * from turn where attempt_id=a.id order by position desc limit 1) t on true
            join criterion c on c.id=t.criterion_id
            where a.state in ('IN_PROGRESS','EXTENDED','CLOSING') and not a.stalled
              and (a.retry_at is null or a.retry_at<=?)
              and (a.rate_limit_until is null or a.rate_limit_until<=?)
              and t.status in ('QUESTION','TTS','TRANSLATE','TRANSCRIBE','GRADE','SCORED')
            order by a.id limit 1
            """).params(Exam.now(),Exam.now()).query().listOfRows().stream().findFirst();
        if (candidate.isEmpty()) {
            liveTranscript();
            return;
        }
        var turn = candidate.get();
        long attempt = (Long)turn.get("attempt_id");
        long id = (Long)turn.get("id");
        String stage = (String)turn.get("status");
        try {
            Runnable publish = switch (stage) {
                case "QUESTION" -> question(attempt,id,turn);
                case "TRANSLATE" -> translated(id,turn);
                case "TTS" -> spoken(id,turn);
                case "TRANSCRIBE" -> transcript(id,attempt);
                case "GRADE" -> grade(attempt,id,turn);
                case "SCORED" -> () -> {};
                default -> throw new IllegalStateException("Unexpected work stage");
            };
            tx.executeWithoutResult(status -> {
                var row = exam.locked(attempt);
                var latest = exam.latest(row);
                if (!Objects.equals(latest.get("id"),id) || !Objects.equals(latest.get("status"),stage)) return;
                publish.run();
                db.sql("""
                    update attempt set retry_at=null,rate_limit_until=null,stalled=false,
                      clock_at=case when state in ('IN_PROGRESS','EXTENDED') then coalesce(clock_at,?) else clock_at end
                    where id=?
                    """).params(Exam.now(),attempt).update();
                if (stage.equals("GRADE") || stage.equals("SCORED")) {
                    if (Set.of("IN_PROGRESS","EXTENDED","CLOSING").contains(row.get("state"))) exam.advance(exam.locked(attempt));
                }
            });
        } catch (Exception e) {
            LOG.warn("exam_work_failed attempt={} turn={} stage={} type={}",attempt,id,stage,e.getClass().getSimpleName());
            tx.executeWithoutResult(status -> {
                var row = exam.locked(attempt);
                var latest = exam.latest(row);
                if (!Objects.equals(latest.get("id"),id) || !Objects.equals(latest.get("status"),stage)) return;
                if (e instanceof LanguageModel.RateLimited limit) {
                    if (row.get("clock_at") != null) exam.stopClock(row,Exam.now());
                    db.sql("update attempt set rate_limit_until=?,retry_at=null,stalled=false where id=?")
                        .params(Exam.now()+limit.retryAfterMillis(),attempt).update();
                } else if (stage.equals("TTS")) {
                    db.sql("update turn set status='READY',audio_fallback=true where id=?").param(id).update();
                } else if (row.get("retry_at") == null) {
                    db.sql("update attempt set retry_at=?,rate_limit_until=null where id=?").params(Exam.now()+2500,attempt).update();
                } else {
                    db.sql("update attempt set stalled=true where id=?").param(attempt).update();
                }
            });
        }
    }

    private Runnable question(long attempt,long id,Map<String,Object> turn) throws IOException {
        String criterion = criterion(turn);
        String context = context(attempt,criterion,6000);
        var past = db.sql("""
            select question,answer_text,transcript from turn where attempt_id=? and status='SCORED'
            order by position desc limit 2
            """).param(attempt).query().listOfRows().reversed();
        var history = new StringBuilder();
        for (var previous : past) {
            boolean clarify = Boolean.TRUE.equals(turn.get("live_interview")) && Exam.clarificationRequested(previous);
            history.append("\nQuestion: ").append(prefix(Objects.toString(previous.get("question"),""),400))
                .append(clarify ? "\nClarification requested: " : "\nAnswer: ")
                .append(prefix(Objects.toString(previous.get("answer_text"),Objects.toString(previous.get("transcript"),"")),500));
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

    private record Fragment(String storageKey, String transcript) {}

    private List<Fragment> fragments(long turn) {
        return db.sql("select storage_key,transcript from audio_part where turn_id=? order by sequence")
            .param(turn).query(Fragment.class).list();
    }

    private void liveTranscript() {
        var candidate = db.sql("""
            select t.id,t.recording_take from turn t join attempt a on a.id=t.attempt_id
            where a.state in ('IN_PROGRESS','EXTENDED') and t.status='READY'
              and (t.stt_retry_at is null or t.stt_retry_at <= ?)
              and (select count(*) from audio_part p where p.turn_id=t.id and p.transcript is null)
                  >= case when t.recording then 4 else 1 end
            order by t.id limit 1
            """).param(Exam.now()).query().listOfRows().stream().findFirst();
        if (candidate.isEmpty()) return;
        var turn = candidate.get();
        long id = (Long)turn.get("id");
        try {
            transcribePending(fragments(id),true);
            db.sql("update turn set stt_retry_at=null where id=? and recording_take=?")
                .params(id,turn.get("recording_take")).update();
        } catch (RuntimeException e) {
            db.sql("update turn set stt_retry_at=? where id=? and recording_take=?")
                .params(Exam.now()+8000,id,turn.get("recording_take")).update();
            LOG.info("live_transcription_unavailable turn={}",id);
        }
    }

    private Runnable transcript(long id,long attempt) {
        boolean incomplete = false;
        try {
            transcribePending(fragments(id),false);
        } catch (RuntimeException e) {
            incomplete = true;
            LOG.info("answer_transcription_incomplete turn={}",id);
        }
        String text = String.join(" ",fragments(id).stream().map(Fragment::transcript)
            .filter(Objects::nonNull).filter(value -> !value.isBlank()).toList()).strip();
        boolean partial = incomplete;
        return () -> {
            try {
                var recording = audio.consolidate(id);
                var owner = exam.locked(attempt);
                boolean review = Boolean.TRUE.equals(owner.get("live_interview")) && !"CLOSING".equals(owner.get("state"));
                long now = Exam.now();
                db.sql("""
                    update turn set transcript=:raw,answer_text=coalesce(answer_text,:draft),
                      answer_audio_key=:audio,answer_duration_ms=:duration,stt_incomplete=:partial,status=:stage,
                      answer_id=coalesce(answer_id,gen_random_uuid()),
                      review_until=:reviewUntil,review_limit=:reviewLimit,
                      answer_submitted_at=case when :review then null else now() end
                    where id=:id
                    """).param("raw",text).param("draft",text)
                    .param("audio",recording == null ? null : recording.key())
                    .param("duration",recording == null ? null : recording.durationMs())
                    .param("partial",partial).param("stage",review ? "REVIEW" : "GRADE").param("review",review)
                    .param("reviewUntil",review ? now+Exam.REVIEW_MS : null)
                    .param("reviewLimit",review ? now+Exam.REVIEW_LIMIT_MS : null).param("id",id).update();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
    }

    private void transcribePending(List<Fragment> fragments,boolean singleBatch) {
        var batch = new ArrayList<Fragment>();
        var buffers = new ArrayList<byte[]>();
        int size = 0;
        int limit = singleBatch ? 192_000 : 640_000;
        for (var part : fragments) {
            if (part.transcript() != null) continue;
            byte[] wav = audio.read(part.storageKey());
            if (!batch.isEmpty() && size + wav.length - 44 > limit) {
                transcribeBatch(batch,buffers,size);
                if (singleBatch) return;
                buffers.clear();
                batch.clear();
                size = 0;
            }
            buffers.add(wav);
            batch.add(part);
            size += wav.length - 44;
        }
        if (!batch.isEmpty()) transcribeBatch(batch,buffers,size);
    }

    private void transcribeBatch(List<Fragment> batch,List<byte[]> buffers,int size) {
        var merged = java.nio.ByteBuffer.allocate(44+size);
        merged.put(ExamAudio.wavHeader(buffers.getFirst(),size));
        for (byte[] wav : buffers) merged.put(wav,44,wav.length-44);
        String text = stt.transcribe(merged.array());
        tx.executeWithoutResult(status -> {
            for (int i=0; i<batch.size(); i++) {
                db.sql("update audio_part set transcript=? where storage_key=? and transcript is null")
                    .params(i==0 ? text : "",batch.get(i).storageKey()).update();
            }
        });
    }

    private Runnable grade(long attempt,long id,Map<String,Object> turn) throws IOException {
        String criterion = criterion(turn);
        String transcript = Objects.toString(turn.get("answer_text"),Objects.toString(turn.get("transcript"),""));
        boolean clarifying = Boolean.TRUE.equals(turn.get("live_interview")) && Exam.clarificationRequested(turn);
        var award = clarifying ? new LanguageModel.Award(0,"Student asked for the question to be clarified. No points awarded for this turn.",false)
            : transcript.isBlank()
            ? new LanguageModel.Award(0,"No intelligible answer was transcribed.",true)
            : llm.grade(criterion,(Integer)turn.get("max_points"),(String)turn.get("question"),
                prefix(transcript,7500),context(attempt,criterion,7500));
        return () -> {
            db.sql("insert into evidence(turn_id,points,justification) values (?,?,?) on conflict do nothing")
                .params(id,award.points(),award.justification()).update();
            db.sql("update turn set uncertainty=?,status='SCORED',answer_id=coalesce(answer_id,gen_random_uuid()),answer_submitted_at=coalesce(answer_submitted_at,now()) where id=?").params(award.uncertain() || Boolean.TRUE.equals(turn.get("stt_incomplete")),id).update();
        };
    }

    private String context(long attempt,String topic,int budget) throws IOException {
        var sources = db.sql("""
            select m.* from attempt_source s join material m on m.id=s.material_id where s.attempt_id=? order by m.kind
            """).param(attempt).query().listOfRows();
        StringBuilder context = new StringBuilder();
        for (var source : sources) {
            context.append(source.get("kind")).append(' ').append(source.get("id")).append('\n')
                .append(materials.context(source,budget/sources.size(),topic)).append("\n\n");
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
        purgeRecordings("question_audio_key");
        purgeRecordings("answer_audio_key");
    }

    private void purgeRecordings(String column) {
        var recordings = db.sql("""
            select t.id,t.%s as storage_key from turn t join attempt a on a.id=t.attempt_id
            where a.state in ('EVALUATED','FINALIZED','INTERRUPTED') and a.updated_at < now()-interval '30 days'
              and t.%s is not null
            """.formatted(column,column)).query().listOfRows();
        for (var item : recordings) {
            try {
                audio.delete((String)item.get("storage_key"));
                db.sql("update turn set "+column+"=null where id=?").param(item.get("id")).update();
            } catch (IOException e) {
                LOG.warn("expired_audio_purge_failed turn={}",item.get("id"));
            }
        }
    }
}
