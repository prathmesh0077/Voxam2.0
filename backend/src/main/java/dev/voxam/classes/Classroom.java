package dev.voxam.classes;

import dev.voxam.Api.User;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import static dev.voxam.Api.*;

@RestController
@RequestMapping("/api/classes")
public class Classroom {
    private static final int LAST_CARD_COLOR = 13;
    private final JdbcClient db;

    public Classroom(JdbcClient db) { this.db = db; }

    @GetMapping
    List<Map<String, Object>> classes(HttpServletRequest request) {
        User who = user(request);
        return db.sql("""
            select c.id,c.name,c.color,a.name as teacher, c.teacher_id, a.avatar_id, a.photo_key as photo_version,
              (select min(e.closes_at) from evaluation e where e.class_id=c.id and e.published
               and e.stopped_at is null and e.closes_at>now() and not exists
                 (select 1 from attempt v where v.student_id=:user and v.evaluation_id=e.id and v.state in ('EVALUATED','FINALIZED'))) as next_due
            from classroom c join account a on a.id=c.teacher_id
            where c.deleted_at is null and (:admin or c.teacher_id=:user or exists
              (select 1 from membership m where m.class_id=c.id and m.student_id=:user))
            order by c.name
            """).param("admin", who.role().equals("ADMIN")).param("user", who.id()).query().listOfRows();
    }

    @GetMapping("/{id}")
    Map<String, Object> detail(@PathVariable long id, HttpServletRequest request) {
        return access(id, user(request));
    }

    public Map<String, Object> access(long id, User who) {
        return db.sql("""
            select c.id,c.name,c.color,a.name as teacher,c.teacher_id,a.avatar_id,a.photo_key as photo_version
            from classroom c join account a on a.id=c.teacher_id where c.id=? and c.deleted_at is null
              and (? or c.teacher_id=? or exists
                   (select 1 from membership where class_id=c.id and student_id=?))
            """).params(id, who.role().equals("ADMIN"), who.id(), who.id()).query().listOfRows().stream().findFirst().orElseThrow(() -> missing());
    }

    @DeleteMapping("/{id}")
    @Transactional
    void delete(@PathVariable long id, HttpServletRequest request) {
        var teacher = user(request,"TEACHER");
        lockOwned(id,teacher);
        boolean active = db.sql("select exists (select 1 from evaluation e where e.class_id=? and "
            + Evaluations.CAN_STOP + ")").param(id).query(Boolean.class).single();
        if (active) throw conflict("Stop all active evaluations before deleting this class.");
        db.sql("update classroom set deleted_at=now() where id=?").param(id).update();
    }

    void lockOwned(long id, User teacher) {
        db.sql("select id from classroom where id=? and teacher_id=? and deleted_at is null for update")
            .params(id,teacher.id()).query(Long.class).optional().orElseThrow(() -> missing());
    }

    @PostMapping
    Map<String, Object> create(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        User who = user(request, "TEACHER");
        String code = token(8);
        int color = body.containsKey("color") ? number(body,"color",0,LAST_CARD_COLOR) : 0;
        long id = db.sql("insert into classroom(teacher_id,name,code_hash,color) values (?,?,?,?) returning id")
            .params(who.id(), field(body,"name",120), hash(code), color).query(Long.class).single();
        return Map.of("id", id, "code", code);
    }

    @PatchMapping("/{id}/color")
    void changeColor(@PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest request) {
        User who = user(request,"TEACHER");
        int color = number(body,"color",0,LAST_CARD_COLOR);
        if (db.sql("update classroom set color=? where id=? and teacher_id=? and deleted_at is null")
            .params(color,id,who.id()).update() == 0) throw missing();
    }

    @PostMapping("/join")
    @Transactional
    Map<String, Object> join(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        User who = user(request,"STUDENT");
        long id = db.sql("select id from classroom where code_hash=? and deleted_at is null for share")
            .param(hash(field(body,"code",50).toLowerCase(Locale.ROOT))).query(Long.class).optional().orElseThrow(() -> missing());
        db.sql("insert into membership values (?,?) on conflict do nothing").params(id, who.id()).update();
        return Map.of("id", id);
    }

    @PostMapping("/{id}/join-code/rotate")
    Map<String, String> rotate(@PathVariable long id, HttpServletRequest request) {
        User who = user(request,"TEACHER");
        String code = token(8);
        if (db.sql("update classroom set code_hash=? where id=? and teacher_id=? and deleted_at is null")
            .params(hash(code), id, who.id()).update() == 0) throw missing();
        return Map.of("code",code);
    }

    @GetMapping("/{id}/members")
    List<Map<String, Object>> members(@PathVariable long id, HttpServletRequest request) {
        access(id,user(request,"TEACHER","ADMIN"));
        return db.sql("""
            select a.id,a.email,a.name,a.avatar_id,a.photo_key as photo_version from membership m join account a on a.id=m.student_id where m.class_id=? order by a.name
            """).param(id).query().listOfRows();
    }

    @PostMapping("/{id}/members")
    void addMember(@PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest request) {
        access(id,user(request,"ADMIN"));
        long student = account(body, "STUDENT");
        db.sql("insert into membership values (?,?) on conflict do nothing").params(id,student).update();
    }

    @DeleteMapping("/{id}/members/{student}")
    void removeMember(@PathVariable long id, @PathVariable long student, HttpServletRequest request) {
        access(id,user(request,"ADMIN"));
        db.sql("delete from membership where class_id=? and student_id=?").params(id,student).update();
    }

    @PatchMapping("/{id}/owner")
    void assign(@PathVariable long id, @RequestBody Map<String,Object> body, HttpServletRequest request) {
        access(id,user(request,"ADMIN"));
        db.sql("update classroom set teacher_id=? where id=? and deleted_at is null").params(account(body, "TEACHER"),id).update();
    }

    private long account(Map<String,Object> body, String role) {
        return db.sql("select id from account where email=? and role=? and active")
            .params(field(body,"email",254).toLowerCase(Locale.ROOT),role)
            .query(Long.class).optional().orElseThrow(() -> bad("Select an active " + role.toLowerCase(Locale.ROOT) + "."));
    }
}
