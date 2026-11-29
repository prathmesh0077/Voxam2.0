package dev.voxam.exam;

import dev.voxam.materials.Materials;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;
import static dev.voxam.Api.*;

@RestController
@RequestMapping("/api")
public class Review {
    private final JdbcClient db;
    private final Exam exam;
    private final Materials materials;

    public Review(JdbcClient db,Exam exam,Materials materials) {
        this.db=db;
        this.exam=exam;
        this.materials=materials;
    }

    @GetMapping("/results")
    List<Map<String,Object>> results(HttpServletRequest request) {
        return workspaceAttempts(user(request,"STUDENT","TEACHER"),true);
    }

    @GetMapping("/history")
    List<Map<String,Object>> history(HttpServletRequest request) {
        return workspaceAttempts(user(request,"STUDENT","TEACHER"),false);
    }

    private List<Map<String,Object>> workspaceAttempts(User viewer, boolean finalizedOnly) {
        return db.sql("""
            select a.id,e.title,c.id as class_id,c.name as class_name,s.name as student_name,a.state,a.started_at,a.finalized_at,
              case when a.state='FINALIZED' then a.final_mark end as final_mark
            from attempt a join evaluation e on e.id=a.evaluation_id
              join classroom c on c.id=e.class_id join account s on s.id=a.student_id
            where c.deleted_at is null and a.started_at is not null
              and (not :finalizedOnly or a.state='FINALIZED')
              and ((:teacher and c.teacher_id=:viewer) or (not :teacher and a.student_id=:viewer and exists (
                select 1 from membership m where m.class_id=c.id and m.student_id=:viewer
              )))
            order by a.started_at desc,a.id desc
            """).param("finalizedOnly",finalizedOnly).param("teacher",viewer.role().equals("TEACHER"))
            .param("viewer",viewer.id()).query().listOfRows();
    }

    @GetMapping("/evaluations/{id}/attempts")
    List<Map<String,Object>> list(@PathVariable long id,HttpServletRequest request) {
        var teacher = user(request,"TEACHER");
        return db.sql("""
            select a.id,s.name,s.id as profile_id,s.avatar_id,s.photo_key as photo_version,a.state,a.reason,a.final_mark,a.incidents
            from attempt a join account s on s.id=a.student_id
              join evaluation e on e.id=a.evaluation_id join classroom c on c.id=e.class_id
            where e.id=? and c.teacher_id=? and c.deleted_at is null order by a.id desc
            """).params(id,teacher.id()).query().listOfRows();
    }

    @GetMapping("/attempts/{id}/review")
    Map<String,Object> review(@PathVariable long id,HttpServletRequest request) {
        var teacher = user(request,"TEACHER");
        var result = new LinkedHashMap<>(authorized(id,teacher.id()));
        requireReviewable(result);
        result.put("ai_mark",exam.score(id));
        result.put("turns",db.sql("""
            select t.id,t.answer_id,t.id as question_id,a.student_id,t.position,t.question,t.language,t.transcript,t.answer_text,
              t.answer_submitted_at,t.answer_duration_ms,t.stt_incomplete,t.uncertainty,t.difficulty,
              c.label,c.description,c.points as max_points,e.points,e.justification,
              case when t.answer_audio_key is not null then 1 else
                (select count(*) from audio_part p where p.turn_id=t.id) end as audio_count
            from turn t join attempt a on a.id=t.attempt_id join criterion c on c.id=t.criterion_id left join evidence e on e.turn_id=t.id
            where t.attempt_id=? and t.question is not null order by t.position
            """).param(id).query().listOfRows());
        result.put("events",db.sql("select kind,occurred_at from exam_event where attempt_id=? order by occurred_at")
            .param(id).query().listOfRows());
        result.put("revisions",db.sql("""
            select before_mark,after_mark,reason,r.created_at,a.name,a.id as profile_id,a.avatar_id,a.photo_key as photo_version from mark_revision r join account a on a.id=r.teacher_id
            where r.attempt_id=? order by r.id
            """).param(id).query().listOfRows());
        return result;
    }

    @GetMapping("/attempts/{id}/review/project")
    Map<String,String> project(@PathVariable long id,HttpServletRequest request) throws IOException {
        requireReviewable(authorized(id,user(request,"TEACHER").id()));
        String key = db.sql("""
            select m.storage_key from attempt_source s join material m on m.id=s.material_id
            where s.attempt_id=? and m.kind='PROJECT' and m.status='READY'
            """).param(id).query(String.class).optional().orElseThrow(() -> missing());
        return Map.of("text",materials.projectText(key));
    }

    private void requireReviewable(Map<String,Object> attempt) {
        if (!Set.of("EVALUATED","FINALIZED","INTERRUPTED","CLOSING").contains(attempt.get("state"))) {
            throw conflict("Review is available after the student finishes.");
        }
    }

    @PostMapping("/attempts/{id}/finalize")
    @Transactional
    void finalizeMarks(@PathVariable long id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        var teacher = user(request,"TEACHER");
        authorized(id,teacher.id());
        var attempt = exam.locked(id);
        int mark = number(body,"mark",0,100);
        int version = number(body,"version",0,Integer.MAX_VALUE);
        String reason = field(body,"reason",1000);
        if (!Set.of("EVALUATED","FINALIZED").contains(attempt.get("state"))) throw conflict("Evaluation is still pending.");
        if (!Objects.equals(attempt.get("version"),version)) {
            if (Objects.equals(attempt.get("final_mark"),mark) && version + 1L == (Integer)attempt.get("version")
                && db.sql("select reason from mark_revision where attempt_id=? order by id desc limit 1")
                    .param(id).query(String.class).optional().filter(reason::equals).isPresent()) return;
            throw conflict("Marks changed since this review opened. Reload the review.");
        }
        int before = attempt.get("final_mark") instanceof Integer previous ? previous : exam.score(id);
        db.sql("insert into mark_revision(attempt_id,teacher_id,before_mark,after_mark,reason) values (?,?,?,?,?)")
            .params(id,teacher.id(),before,mark,reason).update();
        db.sql("update attempt set state='FINALIZED',final_mark=?,finalized_at=now(),version=version+1 where id=?")
            .params(mark,id).update();
    }

    @PostMapping("/attempts/{id}/restore")
    @Transactional
    void restore(@PathVariable long id,HttpServletRequest request) {
        user(request,"ADMIN");
        long evaluation = db.sql("select evaluation_id from attempt where id=?")
            .param(id).query(Long.class).optional().orElseThrow(() -> missing());
        exam.lockEvaluationForAttempt(evaluation);
        var attempt = exam.locked(id);
        if (!attempt.get("state").equals("INTERRUPTED")) throw conflict("This attempt is not interrupted.");
        if (attempt.get("stopped_at") != null) throw conflict("The teacher stopped this evaluation.");
        try {
            db.sql("update attempt set state='PAUSED',paused_at=?,reason=null,version=version+1 where id=?")
                .params(Exam.now(),id).update();
            db.sql("insert into exam_event(attempt_id,event_key,kind) values (?,?,'admin_restored')")
                .params(id,token(16)).update();
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw conflict("The exam seat is currently occupied.");
        }
    }

    @GetMapping("/admin/interrupted")
    List<Map<String,Object>> interrupted(HttpServletRequest request) {
        user(request,"ADMIN");
        return db.sql("""
            select a.id,s.name,s.id as profile_id,s.avatar_id,s.photo_key as photo_version,e.title from attempt a join account s on s.id=a.student_id
            join evaluation e on e.id=a.evaluation_id join classroom c on c.id=e.class_id
            where a.state='INTERRUPTED' and e.stopped_at is null and c.deleted_at is null order by a.id desc
            """).query().listOfRows();
    }

    private Map<String,Object> authorized(long attempt,long teacher) {
        return db.sql("""
            select a.id,a.state,a.reason,a.version,a.final_mark,a.incidents,s.name,s.id as profile_id,s.avatar_id,
              s.photo_key as photo_version,e.title,project.label as project_label,project.revision as project_revision
            from attempt a join account s on s.id=a.student_id join evaluation e on e.id=a.evaluation_id
              join classroom c on c.id=e.class_id
              left join lateral (
                select m.label,m.revision from attempt_source src join material m on m.id=src.material_id
                where src.attempt_id=a.id and m.kind='PROJECT'
              ) project on true
            where a.id=? and c.teacher_id=? and c.deleted_at is null
            """).params(attempt,teacher).query().listOfRows().stream().findFirst().orElseThrow(() -> missing());
    }
}
