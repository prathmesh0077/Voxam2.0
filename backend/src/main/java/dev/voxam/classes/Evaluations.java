package dev.voxam.classes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import static dev.voxam.Api.*;

@RestController
@RequestMapping("/api")
public class Evaluations {
    public static final String CAN_STOP = """
        (e.published and e.stopped_at is null and (
            statement_timestamp() between e.opens_at and e.closes_at or exists (
                select 1 from attempt running where running.evaluation_id=e.id
                  and running.state in ('IN_PROGRESS','EXTENDED','PAUSED','AWAITING_END')
            )
        ))
        """;
    private final JdbcClient db;
    private final Classroom classrooms;
    private final ObjectMapper json;

    public Evaluations(JdbcClient db, Classroom classrooms, ObjectMapper json) {
        this.db = db;
        this.classrooms = classrooms;
        this.json = json;
    }

    @GetMapping("/rubric-presets")
    JsonNode presets(HttpServletRequest request) throws JsonProcessingException {
        var teacher = user(request,"TEACHER");
        String presets = db.sql("""
            select coalesce(jsonb_agg(jsonb_build_object('id',id,'name',name,'criteria',criteria)
              order by lower(name),id),'[]'::jsonb)::text from rubric_preset where teacher_id=?
            """).param(teacher.id()).query(String.class).single();
        return json.readTree(presets);
    }

    @PostMapping("/rubric-presets")
    Map<String,Long> savePreset(@RequestBody Map<String,Object> body,HttpServletRequest request) throws JsonProcessingException {
        var teacher = user(request,"TEACHER");
        String name = field(body,"name",80);
        var rubric = criteria(body.get("criteria"));
        long id = db.sql("""
            insert into rubric_preset(teacher_id,name,criteria) values (?,?,cast(? as jsonb))
            on conflict do nothing returning id
            """).params(teacher.id(),name,json.writeValueAsString(rubric)).query(Long.class).optional()
            .orElseThrow(() -> conflict("You already have a rubric preset with this name."));
        return Map.of("id",id);
    }

    @GetMapping("/classes/{id}/evaluations")
    List<Map<String,Object>> list(@PathVariable long id, HttpServletRequest request) {
        var who = user(request);
        classrooms.access(id, who);
        return db.sql("""
            select e.*, a.id as attempt_id, a.state as attempt_state, a.final_mark,
              e.published and e.stopped_at is null and now() between e.opens_at and e.closes_at as accepting,
              %s as can_stop,
              now() > e.closes_at as expired,
              e.published
                and exists (select 1 from membership m where m.class_id=e.class_id)
                and not exists (
                  select 1 from membership m where m.class_id=e.class_id and not exists (
                    select 1 from attempt graded
                    where graded.evaluation_id=e.id and graded.student_id=m.student_id and graded.state='FINALIZED'
                  )
                ) as all_students_graded
            from evaluation e left join attempt a on a.evaluation_id=e.id and a.student_id=?
            where e.class_id=? and (e.published or ?) order by coalesce(e.stopped_at,e.closes_at) desc,e.id desc
            """.formatted(CAN_STOP)).params(who.id(),id,!who.role().equals("STUDENT")).query().listOfRows();
    }

    @PostMapping("/classes/{id}/evaluations")
    @Transactional
    Map<String, Long> save(@PathVariable long id, @RequestBody Map<String,Object> body, HttpServletRequest request) {
        classrooms.lockOwned(id,user(request,"TEACHER"));
        return saveDraft(id,null,body);
    }

    @GetMapping("/evaluations/{id}/draft")
    Map<String,Object> draft(@PathVariable long id,HttpServletRequest request) {
        long teacher = user(request,"TEACHER").id();
        var result = db.sql("""
            select e.* from evaluation e join classroom c on c.id=e.class_id
            where e.id=? and c.teacher_id=? and c.deleted_at is null and not e.published
            """).params(id,teacher).query().listOfRows().stream().findFirst().orElseThrow(() -> missing());
        result.put("criteria",db.sql("select label,description,points from criterion where evaluation_id=? order by id")
            .param(id).query().listOfRows());
        return result;
    }

    @PatchMapping("/evaluations/{id}")
    @Transactional
    Map<String,Long> edit(@PathVariable long id,@RequestBody Map<String,Object> body,HttpServletRequest request) {
        var teacher = user(request,"TEACHER");
        long classroom = db.sql("""
            select e.class_id from evaluation e join classroom c on c.id=e.class_id
            where e.id=? and c.teacher_id=? and c.deleted_at is null and not e.published
            """).params(id,teacher.id()).query(Long.class).optional().orElseThrow(() -> missing());
        classrooms.lockOwned(classroom,teacher);
        db.sql("select id from evaluation where id=? and not published for update")
            .param(id).query(Long.class).optional().orElseThrow(() -> missing());
        return saveDraft(classroom,id,body);
    }

    private Map<String,Long> saveDraft(long id,Long existing,Map<String,Object> body) {
        OffsetDateTime opens = date(body, "opensAt");
        OffsetDateTime closes = date(body, "closesAt");
        if (!closes.isAfter(opens)) throw bad("Closing time must follow opening time.");
        Long syllabus = body.get("syllabusId") == null ? null : (long) number(body,"syllabusId",1,Integer.MAX_VALUE);
        if (syllabus != null && db.sql("select id from material where id=? and class_id=? and kind='SYLLABUS' and status='READY'")
            .params(syllabus,id).query(Long.class).optional().isEmpty()) throw bad("Choose a ready syllabus in this class.");
        boolean project = Boolean.TRUE.equals(body.get("requiresProject"));
        if (!project && syllabus == null) throw bad("Select a project, syllabus, or both.");
        int initial = number(body,"initialSeconds",15,3600);
        int difficulty = number(body,"difficulty",1,5);
        int cap = number(body,"capSeconds",initial,5400);
        Integer maxQuestions = body.get("maxQuestions") == null ? null : number(body,"maxQuestions",1,100);
        var rubric = criteria(body.get("criteria"));
        var statement = existing == null ? db.sql("""
            insert into evaluation(class_id,title,opens_at,closes_at,requires_project,syllabus_id,
              pass_mark,initial_seconds,cap_seconds,difficulty,difficulty_floor,max_questions)
            values (:class,:title,:opens,:closes,:project,:syllabus,:pass,:initial,:cap,:difficulty,:floor,:maxQuestions) returning id
            """).param("class",id) : db.sql("""
            update evaluation set title=:title,opens_at=:opens,closes_at=:closes,requires_project=:project,
              syllabus_id=:syllabus,pass_mark=:pass,initial_seconds=:initial,cap_seconds=:cap,
              difficulty=:difficulty,difficulty_floor=:floor,max_questions=:maxQuestions where id=:id returning id
            """).param("id",existing);
        long evaluation = statement.param("title",field(body,"title",150)).param("opens",opens).param("closes",closes)
            .param("project",project).param("syllabus",syllabus).param("pass",number(body,"passMark",1,100))
            .param("initial",initial).param("cap",cap).param("difficulty",difficulty).param("maxQuestions",maxQuestions)
            .param("floor",number(body,"difficultyFloor",1,difficulty)).query(Long.class).single();
        if (existing != null) db.sql("delete from criterion where evaluation_id=?").param(evaluation).update();
        for (Rule rule : rubric) {
            db.sql("insert into criterion(evaluation_id,label,description,points) values (?,?,?,?)")
                .params(evaluation,rule.label(),rule.description(),rule.points()).update();
        }
        return Map.of("id",evaluation);
    }

    record Rule(String label, String description, int points) {}

    private List<Rule> criteria(Object input) {
        if (!(input instanceof List<?> entries) || entries.isEmpty() || entries.size() > 12) {
            throw bad("Add between 1 and 12 rubric criteria.");
        }
        List<Rule> rubric = new ArrayList<>();
        for (Object item : entries) {
            if (!(item instanceof Map<?,?> entry)) throw bad("Invalid rubric criterion.");
            var values = new HashMap<String, Object>();
            entry.forEach((key,value) -> values.put(String.valueOf(key), value));
            rubric.add(new Rule(field(values,"label",100),field(values,"description",800),number(values,"points",1,100)));
        }
        if (rubric.stream().mapToInt(Rule::points).sum() != 100) throw bad("Rubric points must add up to 100.");
        return rubric;
    }

    @PostMapping("/evaluations/{id}/publish")
    @Transactional
    void publish(@PathVariable long id, HttpServletRequest request) {
        var teacher = user(request,"TEACHER");
        long classroom = db.sql("select class_id from evaluation where id=?").param(id)
            .query(Long.class).optional().orElseThrow(() -> missing());
        classrooms.lockOwned(classroom,teacher);
        db.sql("update evaluation set published=true where id=?").param(id).update();
    }

    private OffsetDateTime date(Map<String,Object> body, String field) {
        try {
            return OffsetDateTime.parse(field(body,field,40));
        } catch (DateTimeParseException e) {
            throw bad("Enter a valid " + field + " time.");
        }
    }
}
