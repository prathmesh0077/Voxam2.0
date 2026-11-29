package dev.voxam.exam;

import dev.voxam.Api.User;
import dev.voxam.classes.Evaluations;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import static dev.voxam.Api.*;

@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
@RestController
@RequestMapping("/api")
public class Exam {
    private static final Set<String> LIVE = Set.of("IN_PROGRESS","EXTENDED");
    private static final Set<String> LANGUAGES = Set.of("en-IN","hi-IN","mr-IN","bn-IN","ta-IN","te-IN",
        "gu-IN","kn-IN","ml-IN","pa-IN","od-IN");

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final ExamAudio audio;
    private final boolean textRehearsal;

    public Exam(JdbcClient db, TransactionTemplate tx, ExamAudio audio,
                @org.springframework.beans.factory.annotation.Value("${VOXAM_FAKE_PROVIDERS:false}") boolean textRehearsal) {
        this.db = db;
        this.tx = tx;
        this.audio = audio;
        this.textRehearsal = textRehearsal;
    }

    @PostMapping("/evaluations/{id}/attempts")
    Map<String, Long> prepare(@PathVariable long id, @RequestBody(required=false) Map<String,Object> body,
                              HttpServletRequest request) {
        var student = user(request,"STUDENT");
        return tx.execute(status -> {
            lockEvaluationForAttempt(id);
            var existing = db.sql("""
                select a.id from attempt a join evaluation e on e.id=a.evaluation_id
                join membership m on m.class_id=e.class_id and m.student_id=a.student_id
                where a.evaluation_id=? and a.student_id=?
                """)
                .params(id,student.id()).query(Long.class).optional();
            if (existing.isPresent()) return Map.of("id",existing.get());
            var evaluation = db.sql("""
                select e.* from evaluation e join membership m on m.class_id=e.class_id
                where e.id=? and m.student_id=? and e.published and e.stopped_at is null
                  and statement_timestamp() between e.opens_at and e.closes_at
                """).params(id,student.id()).query().listOfRows().stream().findFirst().orElseThrow(() -> missing());
            List<Long> sources = new ArrayList<>();
            if (evaluation.get("syllabus_id") instanceof Long syllabus) sources.add(syllabus);
            if (Boolean.TRUE.equals(evaluation.get("requires_project"))) {
                if (body == null) throw bad("Choose a project for this viva.");
                long project = number(body,"projectId",1,Integer.MAX_VALUE);
                sources.add(db.sql("""
                    select id from material where id=? and owner_id=? and kind='PROJECT' and status='READY'
                      and deleted_at is null for share
                    """).params(project,student.id()).query(Long.class).optional()
                    .orElseThrow(() -> conflict("Choose one of your projects that has finished analysis.")));
            }
            long attempt = db.sql("insert into attempt(evaluation_id,student_id) values (?,?) returning id")
                .params(id,student.id()).query(Long.class).single();
            sources.forEach(source -> db.sql("insert into attempt_source values (?,?)").params(attempt,source).update());
            return Map.of("id",attempt);
        });
    }

    @PostMapping("/evaluations/{id}/stop")
    void stopEvaluation(@PathVariable long id, HttpServletRequest request) {
        var teacher = user(request,"TEACHER");
        tx.executeWithoutResult(status -> {
            var evaluation = db.sql("""
                select e.stopped_at
                from evaluation e join classroom c on c.id=e.class_id
                where e.id=? and c.teacher_id=? and c.deleted_at is null for update of e
                """).params(id,teacher.id()).query().listOfRows().stream().findFirst().orElseThrow(() -> missing());
            if (evaluation.get("stopped_at") != null) return;
            boolean active = db.sql("select " + Evaluations.CAN_STOP + " from evaluation e where e.id=?")
                .param(id).query(Boolean.class).single();
            if (!active) throw conflict("Only active evaluations can be stopped.");
            db.sql("update evaluation set stopped_at=now() where id=?").param(id).update();
            var attempts = db.sql("""
                select id from attempt where evaluation_id=? and state in ('IN_PROGRESS','EXTENDED','PAUSED','INTERRUPTED','AWAITING_END')
                order by id for update
                """).param(id).query(Long.class).list();
            for (long attempt : attempts) close(locked(attempt),"evaluation_stopped");
        });
    }

    @GetMapping("/attempts/{id}")
    Map<String,Object> snapshot(@PathVariable long id, HttpServletRequest request) {
        var student = user(request,"STUDENT");
        return tx.execute(status -> snapshot(owned(id,student,true)));
    }

    @PostMapping("/attempts/{id}/start")
    Map<String,Object> start(@PathVariable long id, @RequestBody Map<String,Object> body, HttpServletRequest request) {
        var student = user(request,"STUDENT");
        boolean voice = !Boolean.FALSE.equals(body.get("voice"));
        if (!voice && !textRehearsal) throw bad("Use the spoken viva in live mode.");
        if (!Boolean.TRUE.equals(body.get("consent")) || !Boolean.TRUE.equals(body.get("fullscreen"))
            || voice && !Boolean.TRUE.equals(body.get("devices"))) {
            throw bad("Complete the setup checks before starting.");
        }
        try {
            return tx.execute(status -> {
                lockEvaluationForAttempt((Long) owned(id,student,false).get("evaluation_id"));
                var attempt = owned(id,student,true);
                if (!attempt.get("state").equals("SETUP")) return snapshot(attempt);
                if (!Boolean.TRUE.equals(attempt.get("accepting"))) throw conflict("The evaluation window has closed.");
                db.sql("""
                    update attempt set state='IN_PROGRESS', voice=?, live_interview=?, consent_version='pilot-v1', heartbeat_at=?
                    where id=?
                    """).params(voice,voice && Boolean.TRUE.equals(body.get("liveInterview")),now(),id).update();
                nextTurn(attempt);
                return snapshot(owned(id,student,true));
            });
        } catch (DuplicateKeyException e) {
            throw conflict("Another student is taking a viva. Try again once the seat is available.");
        }
    }

    @PostMapping("/attempts/{id}/heartbeat")
    Map<String,Object> heartbeat(@PathVariable long id, HttpServletRequest request) {
        var student = user(request,"STUDENT");
        return tx.execute(status -> {
            var attempt = owned(id,student,true);
            tick(attempt);
            db.sql("update attempt set heartbeat_at=? where id=? and state in ('IN_PROGRESS','EXTENDED')")
                .params(now(),id).update();
            return snapshot(owned(id,student,true));
        });
    }

    @PostMapping("/attempts/{id}/resume")
    Map<String,Object> resume(@PathVariable long id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        if (!Boolean.TRUE.equals(body.get("fullscreen"))) throw bad("Enter fullscreen before resuming.");
        return tx.execute(status -> {
            var attempt = owned(id,student,true);
            if (attempt.get("state").equals("PAUSED")) {
                db.sql("""
                    update attempt set state=phase, paused_at=null, heartbeat_at=?,clock_at=null,
                    stalled=false,retry_at=null where id=?
                    """).params(now(),id).update();
                long reviewResumed = now();
                db.sql("""
                    update turn set review_until=greatest(review_until,?),review_limit=greatest(review_limit,?)
                    where attempt_id=? and status='REVIEW'
                    """).params(reviewResumed+REVIEW_MS,reviewResumed+REVIEW_MS,id).update();
            }
            if (Boolean.TRUE.equals(body.get("liveInterview")) && Boolean.TRUE.equals(attempt.get("voice"))) {
                db.sql("update attempt set live_interview=true where id=? and state in ('IN_PROGRESS','EXTENDED')")
                    .param(id).update();
            }
            return snapshot(owned(id,student,true));
        });
    }

    @PostMapping("/attempts/{id}/events")
    Map<String,Object> incident(@PathVariable long id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        String key = field(body,"key",70);
        String kind = field(body,"kind",25);
        if (!Set.of("fullscreen_exit","page_hidden","window_blur").contains(kind)) throw bad("Unknown exam event.");
        return tx.execute(status -> {
            var attempt = owned(id,student,true);
            if (!LIVE.contains(attempt.get("state")) && !attempt.get("state").equals("PAUSED")) return snapshot(attempt);
            int inserted = db.sql("insert into exam_event(attempt_id,event_key,kind) values (?,?,?) on conflict do nothing")
                .params(id,key,kind).update();
            if (inserted == 1) {
                int strikes = (Integer) attempt.get("incidents") + 1;
                db.sql("update attempt set incidents=? where id=?").params(strikes,id).update();
                if (strikes >= 3) close(attempt,"focus_limit");
            }
            return snapshot(owned(id,student,true));
        });
    }

    @PostMapping("/turns/{id}/ready")
    void ready(@PathVariable long id,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        tx.executeWithoutResult(status -> {
            var attempt = turnOwner(id,student);
            if (!LIVE.contains(attempt.get("state")) || !current(id,attempt).get("status").equals("READY")) return;
            long now = now();
            db.sql("update attempt set clock_at=coalesce(clock_at,?) where id=?").params(now,attempt.get("id")).update();
            db.sql("update turn set opened_at=coalesce(opened_at,now()) where id=?").param(id).update();
        });
    }

    @PostMapping("/turns/{id}/language")
    void language(@PathVariable long id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        String language = field(body,"language",10);
        if (!LANGUAGES.contains(language)) throw bad("Choose a supported examiner language.");
        tx.executeWithoutResult(status -> {
            var attempt = turnOwner(id,student);
            var turn = current(id,attempt);
            if (!LIVE.contains(attempt.get("state")) || !turn.get("status").equals("READY")
                || (Boolean.TRUE.equals(turn.get("recording")) || nextPart(id) > 0)) throw conflict("Finish your answer before changing language.");
            if (language.equals(turn.get("language"))) return;
            stopClock(attempt,now());
            db.sql("""
                update turn set target_language=?,status='TRANSLATE',opened_at=null where id=?
                """).params(language,id).update();
        });
    }

    @PostMapping("/turns/{id}/recording/start")
    Map<String,Integer> record(@PathVariable long id,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        return tx.execute(status -> {
            var attempt = turnOwner(id,student);
            if (!LIVE.contains(attempt.get("state")) || attempt.get("clock_at") == null
                || !Boolean.TRUE.equals(attempt.get("voice")) || !current(id,attempt).get("status").equals("READY")) {
                throw conflict("This question is not ready for recording.");
            }
            db.sql("update turn set recording=true where id=?").param(id).update();
            return Map.of("next_part",nextPart(id));
        });
    }

    @PostMapping("/turns/{id}/recording/stop")
    void stopRecording(@PathVariable long id,@RequestParam int take,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        tx.executeWithoutResult(status -> {
            var attempt = turnOwner(id,student);
            var turn = current(id,attempt);
            if (Objects.equals(turn.get("recording_take"),take)) {
                db.sql("update turn set recording=false where id=?").param(id).update();
            }
        });
    }

    @PostMapping("/turns/{id}/recording/reset")
    Map<String,Object> resetRecording(@PathVariable long id,@RequestParam int take,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        return tx.execute(status -> {
            var attempt = turnOwner(id,student);
            var turn = current(id,attempt);
            if (!LIVE.contains(attempt.get("state")) || !"READY".equals(turn.get("status"))) {
                throw conflict("This question is no longer accepting a new recording.");
            }
            if (Objects.equals(turn.get("recording_take"),take)) {
                audio.discardParts(id);
                db.sql("""
                    update turn set recording=false, recording_take=recording_take+1, answer_text=null, stt_retry_at=null, last_audio_at=null
                    where id=?
                    """).param(id).update();
            }
            return snapshot(attempt);
        });
    }

    @PutMapping("/turns/{id}/draft")
    void saveDraft(@PathVariable long id,@RequestParam int take,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        String text = editedText(body);
        tx.executeWithoutResult(status -> {
            var attempt = turnOwner(id,student);
            var turn = latest(attempt);
            if (LIVE.contains(attempt.get("state")) && Objects.equals(turn.get("id"),id)
                && Set.of("READY","REVIEW").contains(turn.get("status")) && Objects.equals(turn.get("recording_take"),take)) {
                db.sql("""
                    update turn set answer_text=?, review_until=case when review_until is not null
                      then least(review_limit,greatest(review_until,?)) end where id=?
                    """).params(text,now()+REVIEW_MS,id).update();
            }
        });
    }

    @PutMapping(value="/turns/{id}/audio-parts/{sequence}",consumes="audio/wav")
    void saveAudio(@PathVariable long id,@PathVariable int sequence,@RequestParam(defaultValue="0") int take,HttpServletRequest request) throws java.io.IOException {
        var student = user(request,"STUDENT");
        byte[] wav = request.getInputStream().readNBytes(650_001);
        audio.validate(wav);
        if (wav.length > 32_044) throw bad("Recording data exceeded one second.");
        tx.executeWithoutResult(status -> {
            var attempt = turnOwner(id,student);
            var turn = current(id,attempt);
            if (!Objects.equals(turn.get("recording_take"),take)) throw conflict("This recording has been replaced.");
            if (sequence < 0 || sequence >= 5500) throw bad("Recording part exceeds the limit.");
            var previous = db.sql("select digest from audio_part where turn_id=? and sequence=?")
                .params(id,sequence).query(String.class).optional();
            if (previous.isPresent()) {
                if (!previous.get().equals(digest(wav))) throw conflict("This audio part has already been saved.");
                return;
            }
            if (!LIVE.contains(attempt.get("state")) || !turn.get("status").equals("READY")
                || !Boolean.TRUE.equals(turn.get("recording")) || attempt.get("clock_at") == null) {
                throw conflict("Recording has stopped.");
            }
            long available = answerDeadline(attempt,turn,now()) - elapsed(attempt,now());
            if (available < -1500) throw conflict("Recording has stopped.");
            int expected = nextPart(id);
            if (sequence != expected) throw conflict("Send recording parts in order.");
            String key = audio.store(wav);
            db.sql("insert into audio_part(turn_id,sequence,storage_key,digest) values (?,?,?,?)")
                .params(id,sequence,key,digest(wav)).update();
            db.sql("update turn set last_audio_at=? where id=?").params(now(),id).update();
        });
    }

    @PostMapping("/turns/{id}/finish")
    void finish(@PathVariable long id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        tx.executeWithoutResult(status -> {
            var attempt = turnOwner(id,student);
            var priorStatus = db.sql("select status from turn where id=?").param(id).query(String.class).single();
            if (Set.of("TRANSCRIBE","GRADE","SCORED").contains(priorStatus)) return;
            var turn = current(id,attempt);
            if (!LIVE.contains(attempt.get("state")) || !turn.get("status").equals("READY")
                || attempt.get("clock_at") == null) throw conflict("This question is not accepting answers.");
            boolean voice = Boolean.TRUE.equals(attempt.get("voice"));
            if (voice && nextPart(id) == 0) throw bad("Record an answer before finishing.");
            String answer = voice ? null : field(body,"answer",6000);
            stopClock(attempt,now());
            if (voice) {
                if (body.containsKey("take") && !Objects.equals(turn.get("recording_take"),body.get("take"))) {
                    throw conflict("This recording has been replaced.");
                }
                db.sql("update turn set status='TRANSCRIBE',recording=false,answer_text=coalesce(?,answer_text) where id=?")
                    .params(editedText(body),id).update();
            }
            else db.sql("update turn set status='GRADE',transcript=? where id=?").params(answer,id).update();
        });
    }

    static final long REVIEW_MS = 8000;
    static final long REVIEW_LIMIT_MS = 45000;

    @PostMapping("/attempts/{id}/end")
    Map<String,Object> end(@PathVariable long id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        String action = field(body,"action",10);
        if (!Set.of("submit","give_up","complete").contains(action)) throw bad("Choose whether to submit or give up.");
        return tx.execute(status -> {
            var attempt = owned(id,student,true);
            if ("AWAITING_END".equals(attempt.get("state")) && "complete".equals(action)) {
                db.sql("update attempt set state='EVALUATED',version=version+1 where id=?").param(id).update();
                return snapshot(owned(id,student,true));
            }
            if ("complete".equals(action)) return snapshot(attempt);
            if (!LIVE.contains(attempt.get("state")) && !"PAUSED".equals(attempt.get("state"))) return snapshot(attempt);
            if (Boolean.TRUE.equals(attempt.get("live_interview")) && "submit".equals(action)) {
                throw conflict("Use Give up to leave an interview before its questions are complete.");
            }
            var turn = latest(attempt);
            if ("READY".equals(turn.get("status"))) {
                long turnId = (Long)turn.get("id");
                if ("give_up".equals(action)) {
                    audio.discardParts(turnId);
                    db.sql("update turn set status='SKIPPED',recording=false,answer_text=null where id=?").param(turnId).update();
                } else if (body.get("turnId") instanceof Number currentId && currentId.longValue() == turnId) {
                    String answer = editedText(body);
                    if (Boolean.TRUE.equals(attempt.get("voice")) && Objects.equals(turn.get("recording_take"),body.get("take"))
                        && body.containsKey("answer")) {
                        db.sql("update turn set answer_text=? where id=?").params(answer,turnId).update();
                    } else if (!Boolean.TRUE.equals(attempt.get("voice")) && answer != null && !answer.isBlank()) {
                        db.sql("update turn set transcript=?,status='GRADE' where id=?").params(answer,turnId).update();
                    }
                }
            }
            close(attempt,"submit".equals(action) ? "submitted_early" : "gave_up");
            return snapshot(owned(id,student,true));
        });
    }

    private static String editedText(Map<String,Object> body) {
        if (!body.containsKey("answer")) return null;
        if (!(body.get("answer") instanceof String answer) || answer.length() > 6000) throw bad("The answer must be at most 6000 characters.");
        return answer.strip();
    }

    @PostMapping("/attempts/{id}/retry")
    void retry(@PathVariable long id,HttpServletRequest request) {
        var student = user(request,"STUDENT");
        tx.executeWithoutResult(status -> {
            owned(id,student,true);
            db.sql("update attempt set stalled=false,retry_at=null where id=?").param(id).update();
        });
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=1000)
    void sweep() {
        var attempts = db.sql("select id from attempt where state in ('IN_PROGRESS','EXTENDED','PAUSED')").query(Long.class).list();
        for (long id : attempts) tx.executeWithoutResult(status -> tick(locked(id)));
    }

    @jakarta.annotation.PostConstruct
    void recover() {
        db.sql("""
            update attempt set elapsed_ms=elapsed_ms+case when clock_at is null then 0
              else greatest(0,coalesce(heartbeat_at,clock_at)-clock_at) end,
              phase=state,state='PAUSED',clock_at=null,paused_at=?
            where state in ('IN_PROGRESS','EXTENDED')
            """).param(now()).update();
        db.sql("update turn set recording=false where recording").update();
    }

    private void tick(Map<String,Object> attempt) {
        long time = now();
        if (LIVE.contains(attempt.get("state"))) {
            long heartbeat = (Long) attempt.get("heartbeat_at");
            if (time - heartbeat > 12_000) {
                stopClock(attempt,heartbeat);
                db.sql("update attempt set phase=state,state='PAUSED',paused_at=? where id=?")
                    .params(time,attempt.get("id")).update();
                db.sql("update turn set recording=false where attempt_id=? and recording").param(attempt.get("id")).update();
                db.sql("insert into exam_event(attempt_id,event_key,kind) values (?,?,'connection_paused')")
                    .params(attempt.get("id"),token(16)).update();
                return;
            }
            var current = latest(attempt);
            if ("REVIEW".equals(current.get("status")) && time >= (Long)current.get("review_until")) {
                db.sql("update turn set status='GRADE',answer_submitted_at=now() where id=?")
                    .param(current.get("id")).update();
            }
            if (attempt.get("clock_at") != null && elapsed(attempt,time) >= answerDeadline(attempt,current,time) + 1200) {
                stopClock(attempt,time);
                var turn = latest(attempt);
                if (!turn.isEmpty() && nextPart((Long) turn.get("id")) > 0) {
                    db.sql("update turn set status='TRANSCRIBE',recording=false where id=? and status='READY'")
                        .param(turn.get("id")).update();
                } else if (turn.get("answer_text") instanceof String answer && !answer.isBlank()) {
                    db.sql("update turn set status='GRADE',recording=false where id=? and status='READY'")
                        .param(turn.get("id")).update();
                } else {
                    if (!turn.isEmpty()) db.sql("update turn set status='SKIPPED',recording=false where id=?").param(turn.get("id")).update();
                    advance(locked((Long) attempt.get("id")));
                }
            }
        } else if (attempt.get("state").equals("PAUSED") && time - (Long) attempt.get("paused_at") > 300_000) {
            db.sql("update attempt set state='INTERRUPTED',reason='connection_timeout',version=version+1 where id=?")
                .param(attempt.get("id")).update();
        }
    }

    void advance(Map<String,Object> attempt) {
        long id = (Long) attempt.get("id");
        String state = (String) attempt.get("state");
        if (state.equals("CLOSING")) {
            String complete = Boolean.TRUE.equals(attempt.get("live_interview")) && "focus_limit".equals(attempt.get("reason"))
                ? "AWAITING_END" : "EVALUATED";
            db.sql("update attempt set state=?,version=version+1 where id=?").params(complete,id).update();
            return;
        }
        String next = ExamRules.next(state,(Long) attempt.get("elapsed_ms"),score(id),(Integer) attempt.get("pass_mark"),
            (Integer) attempt.get("initial_seconds"),(Integer) attempt.get("cap_seconds"));
        if (next.equals("EVALUATED")) {
            String reason = (Long)attempt.get("elapsed_ms") >= (Integer)attempt.get("cap_seconds") * 1000L ? "time_limit" : "threshold";
            if (Boolean.TRUE.equals(attempt.get("live_interview"))) {
                db.sql("update attempt set state='AWAITING_END',reason=?,clock_at=null where id=?").params(reason,id).update();
            } else close(attempt,reason);
            return;
        }
        db.sql("update attempt set state=?,phase=? where id=?").params(next,next,id).update();
        var updated = new HashMap<>(attempt);
        updated.put("state",next);
        nextTurn(updated);
    }

    private void close(Map<String,Object> attempt, String reason) {
        long id = (Long) attempt.get("id");
        stopClock(attempt,now());
        var turn = latest(attempt);
        String next = "EVALUATED";
        if ("REVIEW".equals(turn.get("status"))) {
            db.sql("update turn set status='GRADE',answer_submitted_at=now() where id=?").param(turn.get("id")).update();
            next = "CLOSING";
        } else if (!turn.isEmpty() && !Set.of("SCORED","SKIPPED").contains(turn.get("status"))) {
            boolean processing = Set.of("TRANSCRIBE","GRADE").contains(turn.get("status"));
            boolean recorded = nextPart((Long)turn.get("id")) > 0;
            boolean typed = turn.get("answer_text") instanceof String answer && !answer.isBlank();
            next = processing || recorded || typed ? "CLOSING" : "EVALUATED";
            if (!processing) {
                db.sql("update turn set status=?,recording=false where id=?")
                    .params(recorded ? "TRANSCRIBE" : typed ? "GRADE" : "SKIPPED",turn.get("id")).update();
            }
        }
        if ("EVALUATED".equals(next) && "focus_limit".equals(reason) && Boolean.TRUE.equals(attempt.get("live_interview"))) {
            next = "AWAITING_END";
        }
        db.sql("update attempt set state=?,reason=?,version=version+1 where id=?").params(next,reason,id).update();
    }

    private void nextTurn(Map<String,Object> attempt) {
        long id = (Long) attempt.get("id");
        var criterion = db.sql("""
            select c.id,coalesce(max(e.points),0) as awarded,count(t.id) as seen
            from criterion c left join turn t on t.criterion_id=c.id and t.attempt_id=?
            left join evidence e on e.turn_id=t.id where c.evaluation_id=?
            group by c.id,c.points
            order by (count(t.id)=0) desc,(c.points-coalesce(max(e.points),0)) desc,count(t.id),c.id limit 1
            """).params(id,attempt.get("evaluation_id")).query().singleRow();
        var prior = latest(attempt);
        int position = prior.isEmpty() ? 1 : ((Integer) prior.get("position")) + 1;
        int difficulty = (Integer) attempt.get("difficulty");
        if (attempt.get("state").equals("EXTENDED")) {
            int last = prior.isEmpty() ? difficulty : (Integer)prior.get("difficulty");
            difficulty = Math.max((Integer)attempt.get("difficulty_floor"),last - 1);
        }
        boolean clarify = Boolean.TRUE.equals(attempt.get("live_interview")) && clarificationRequested(prior);
        db.sql("insert into turn(attempt_id,position,criterion_id,difficulty,language) values (?,?,?,?,?)")
            .params(id,position,clarify ? prior.get("criterion_id") : criterion.get("id"),
                clarify ? prior.get("difficulty") : difficulty,prior.isEmpty() ? "en-IN" : prior.get("language")).update();
    }

    private static final java.util.regex.Pattern CLARIFICATION = java.util.regex.Pattern.compile(
        "^(?:please )?(?:(?:can|could|would|will) you )?(?:please )?"
        + "(?:repeat|rephrase|clarify|explain|say) (?:that|it|(?:the|your|this) question)"
        + "(?: again)?(?: please)?[.!?]*$",
        java.util.regex.Pattern.CASE_INSENSITIVE);

    static boolean clarificationRequested(Map<String,Object> turn) {
        String response = Objects.toString(turn.get("answer_text"),Objects.toString(turn.get("transcript"),""));
        return response.length() < 100 && CLARIFICATION.matcher(response.strip()).matches();
    }

    int score(long id) {
        return db.sql("""
            select coalesce(sum(best),0)::int from
            (select max(e.points) best from turn t join evidence e on e.turn_id=t.id
             where t.attempt_id=? group by t.criterion_id) scores
            """).param(id).query(Integer.class).single();
    }

    Map<String,Object> locked(long id) {
        return db.sql(BASE + " where a.id=? for update of a").param(id).query().listOfRows().stream().findFirst().orElseThrow(() -> missing());
    }

    void lockEvaluationForAttempt(long evaluation) {
        db.sql("""
            select c.id from classroom c join evaluation e on e.class_id=c.id
            where e.id=? and c.deleted_at is null for share of c
            """).param(evaluation).query(Long.class).optional().orElseThrow(() -> missing());
        db.sql("select id from evaluation where id=? for update").param(evaluation).query(Long.class).single();
    }

    private Map<String,Object> owned(long id,User who,boolean lock) {
        return db.sql(BASE + """
            where a.id=? and a.student_id=? and c.deleted_at is null and exists
                (select 1 from membership where class_id=e.class_id and student_id=a.student_id)
            """ + (lock ? " for update of a" : "")).params(id,who.id()).query().listOfRows().stream().findFirst().orElseThrow(() -> missing());
    }

    private Map<String,Object> turnOwner(long turn,User who) {
        long id = db.sql("select attempt_id from turn where id=?").param(turn).query(Long.class).optional().orElseThrow(() -> missing());
        return owned(id,who,true);
    }

    Map<String,Object> latest(Map<String,Object> attempt) {
        return db.sql("select * from turn where attempt_id=? order by position desc limit 1")
            .param(attempt.get("id")).query().listOfRows().stream().findFirst().orElseGet(Map::of);
    }

    private Map<String,Object> current(long id,Map<String,Object> attempt) {
        var turn = latest(attempt);
        if (!Objects.equals(turn.get("id"),id)) throw conflict("Open the current question.");
        return turn;
    }

    private int nextPart(long turn) {
        return db.sql("select coalesce(max(sequence)+1,0) from audio_part where turn_id=?")
            .param(turn).query(Integer.class).single();
    }

    private Map<String,Object> snapshot(Map<String,Object> attempt) {
        var result = new LinkedHashMap<String,Object>();
        for (String key : List.of("id","title","state","reason","incidents","voice","final_mark","stalled","live_interview","accepting","stopped_at")) {
            result.put(key,attempt.get(key));
        }
        result.put("text_rehearsal",textRehearsal);
        result.put("running",attempt.get("clock_at") != null);
        var turn = latest(attempt);
        long time = now();
        if ((LIVE.contains(attempt.get("state")) || "CLOSING".equals(attempt.get("state")))
            && attempt.get("rate_limit_until") instanceof Long retryAt) {
            result.put("rate_limit_wait_ms",Math.max(0,retryAt-time));
        }
        long limit = elapsed(attempt,time) >= deadline(attempt) ? answerDeadline(attempt,turn,time) : deadline(attempt);
        result.put("remaining_ms",Math.max(0,limit-elapsed(attempt,time)));
        result.put("hard_remaining_ms",Math.max(0,hardDeadline(attempt)-elapsed(attempt,time)));
        if (!turn.isEmpty()) {
            var visible = new LinkedHashMap<String,Object>();
            for (String key : List.of("id","position","question","language","status","audio_fallback","recording")) visible.put(key,turn.get(key));
            visible.put("has_audio",turn.get("question_audio_key") != null);
            visible.put("next_part",nextPart((Long)turn.get("id")));
            visible.put("recording_take",turn.get("recording_take"));
            if ("READY".equals(turn.get("status"))) {
                visible.put("answer_draft",turn.get("answer_text"));
                visible.put("recognition_unavailable",turn.get("stt_retry_at") != null);
                visible.put("live_transcript",db.sql("""
                    select coalesce(left(string_agg(transcript,' ' order by sequence)
                      filter (where transcript<>''),6000),'') from audio_part where turn_id=?
                    """).param(turn.get("id")).query(String.class).single());
            }
            if ("REVIEW".equals(turn.get("status"))) {
                visible.put("answer_draft",turn.get("answer_text"));
                visible.put("live_transcript",turn.get("transcript"));
                visible.put("recognition_unavailable",turn.get("stt_incomplete"));
                visible.put("review_ms",Math.max(0,(Long)turn.get("review_until")-now()));
                visible.put("has_answer_audio",turn.get("answer_audio_key") != null);
            }
            result.put("turn",visible);
        }
        return result;
    }

    private void stopClock(Map<String,Object> attempt,long time) {
        db.sql("update attempt set elapsed_ms=?,clock_at=null where id=?")
            .params(Math.min(Boolean.TRUE.equals(attempt.get("live_interview")) ? hardDeadline(attempt) : deadline(attempt),elapsed(attempt,time)),attempt.get("id")).update();
    }

    private long elapsed(Map<String,Object> attempt,long time) {
        return (Long) attempt.get("elapsed_ms") + (attempt.get("clock_at") instanceof Long start ? Math.max(0,time-start) : 0);
    }

    private long deadline(Map<String,Object> attempt) {
        return ("EXTENDED".equals(attempt.get("phase")) ? (Integer)attempt.get("cap_seconds")
            : (Integer)attempt.get("initial_seconds")) * 1000L;
    }

    private long hardDeadline(Map<String,Object> attempt) {
        return (Integer)attempt.get("cap_seconds")*1000L;
    }

    private long answerDeadline(Map<String,Object> attempt,Map<String,Object> turn,long time) {
        return Boolean.TRUE.equals(attempt.get("live_interview")) && Boolean.TRUE.equals(turn.get("recording"))
            && turn.get("last_audio_at") instanceof Long last && time-last < 2600
            ? hardDeadline(attempt) : deadline(attempt);
    }

    static long now() { return System.currentTimeMillis(); }

    private static final String BASE = """
        select a.*,e.title,e.class_id,e.pass_mark,e.initial_seconds,e.cap_seconds,e.difficulty,e.difficulty_floor,
          e.stopped_at,e.stopped_at is null and statement_timestamp() between e.opens_at and e.closes_at as accepting
        from attempt a join evaluation e on e.id=a.evaluation_id join classroom c on c.id=e.class_id
        """;
}
