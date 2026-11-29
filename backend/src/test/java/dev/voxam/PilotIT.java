package dev.voxam;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.voxam.providers.LanguageModel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.file.Files;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={"VOXAM_FAKE_PROVIDERS=true","VOXAM_ADMIN_EMAIL=admin@college.example",
    "VOXAM_ADMIN_PASSWORD=sample-admin-password"})
@AutoConfigureMockMvc
class PilotIT {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @MockitoSpyBean LanguageModel languageModel;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws IOException {
        String url = System.getenv("VOXAM_TEST_DB_URL");
        if (url == null) {
            var pg = new PostgreSQLContainer<>("postgres:17-alpine");
            pg.start();
            registry.add("spring.datasource.url",pg::getJdbcUrl);
            registry.add("spring.datasource.username",pg::getUsername);
            registry.add("spring.datasource.password",pg::getPassword);
        } else {
            registry.add("spring.datasource.url",() -> url);
            registry.add("spring.datasource.username",() -> Objects.requireNonNullElse(System.getenv("VOXAM_TEST_DB_USER"),"voxam"));
            registry.add("spring.datasource.password",() -> Objects.requireNonNullElse(System.getenv("VOXAM_TEST_DB_PASSWORD"),""));
        }
        var directory = Files.createTempDirectory("voxam-it-");
        registry.add("VOXAM_DATA_DIR",directory::toString);
    }

    @Test
    void oneSeatFocusDedupAndFinalMarks() throws Exception {
        var admin = new Client();
        admin.login("admin@college.example","sample-admin-password");
        var teacher = account(admin,"teacher","TEACHER");
        var student = account(admin,"student","STUDENT");
        var second = account(admin,"second","STUDENT");
        var room = teacher.call("POST","/classes",Map.of("name","Software engineering","color",13),200);
        long classId = room.path("id").asLong();
        String classPath = "/classes/"+classId;
        var classDetails = teacher.call("GET",classPath,null,200);
        assertEquals(13,classDetails.path("color").asInt());
        assertFalse(classDetails.has("section"));
        student.call("POST","/classes/join",Map.of("code",room.path("code").asText()),200);
        second.call("POST","/classes/join",Map.of("code",room.path("code").asText()),200);
        student.call("POST","/classes/join",Map.of("code",room.path("code").asText()),200);
        assertEquals(2,teacher.call("GET","/classes/"+classId+"/members",null,200).size());
        student.call("PATCH",classPath+"/color",Map.of("color",0),403);
        var otherTeacher = account(admin,"other-teacher","TEACHER");
        var preset = Map.of("name","Project rubric","criteria",List.of(
            Map.of("label","Design","description","Explain the main design decisions.","points",55),
            Map.of("label","Testing","description","Describe appropriate tests.","points",45)));
        assertEquals(0,teacher.call("GET","/rubric-presets",null,200).size());
        student.call("GET","/rubric-presets",null,403);
        student.call("POST","/rubric-presets",preset,403);
        teacher.call("POST","/rubric-presets",Map.of("name","Invalid","criteria",List.of(
            Map.of("label","Design","description","Explain the design.","points",55))),400);
        long presetId = teacher.call("POST","/rubric-presets",preset,200).path("id").asLong();
        teacher.call("POST","/rubric-presets",preset,409);
        var savedPreset = teacher.call("GET","/rubric-presets",null,200).get(0);
        assertEquals(presetId,savedPreset.path("id").asLong());
        assertEquals("Testing",savedPreset.path("criteria").get(1).path("label").asText());
        assertEquals(45,savedPreset.path("criteria").get(1).path("points").asInt());
        assertEquals(0,otherTeacher.call("GET","/rubric-presets",null,200).size());
        otherTeacher.call("POST","/rubric-presets",preset,200);
        otherTeacher.call("PATCH",classPath+"/color",Map.of("color",0),404);
        teacher.call("PATCH",classPath+"/color",Map.of("color",14),400);
        teacher.call("PATCH",classPath+"/color",Map.of("color",11),200);
        assertEquals(11,student.call("GET",classPath,null,200).path("color").asInt());
        assertEquals(11,student.call("GET","/classes",null,200).get(0).path("color").asInt());

        assertEquals("fern",teacher.profile("illustration","fern",null,200).path("avatarId").asText());
        assertEquals("fern",student.call("GET","/classes",null,200).get(0).path("avatar_id").asText());
        teacher.profile("illustration","unknown",null,400);
        var unsupported = new MockMultipartFile("photo","forged.png","image/png","not an image".getBytes());
        teacher.profile("photo",null,unsupported,400);
        assertEquals("fern",teacher.call("GET","/session",null,200).path("user").path("avatarId").asText());

        byte[] webp = java.util.Base64.getDecoder().decode("UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoQAAgAAUAmJaACdLoB+AADsAD+8ut//NgVzXPv9//S4P0uD9Lg/9KQAAA=");
        var upload = new MockMultipartFile("photo","profile.webp","image/webp",webp);
        var profile = student.profile("photo",null,upload,200);
        long studentId = profile.path("id").asLong();
        assertFalse(profile.path("photoVersion").asText().isBlank());
        assertEquals(profile.path("photoVersion").asText(),
            student.call("GET","/session",null,200).path("user").path("photoVersion").asText());

        String photoRoute = "/api/profiles/"+studentId+"/photo";
        var photoResult = mvc.perform(request(org.springframework.http.HttpMethod.GET,photoRoute).session(teacher.session))
            .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals("image/png",photoResult.getContentType());
        var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(photoResult.getContentAsByteArray()));
        assertEquals(256,image.getWidth());
        assertEquals(256,image.getHeight());
        mvc.perform(request(org.springframework.http.HttpMethod.GET,photoRoute).session(second.session))
            .andExpect(status().isNotFound());
        mvc.perform(request(org.springframework.http.HttpMethod.GET,photoRoute))
            .andExpect(status().isUnauthorized());

        var removed = student.profile("initial",null,null,200);
        assertTrue(removed.path("photoVersion").isNull());
        assertTrue(removed.path("avatarId").isNull());
        mvc.perform(request(org.springframework.http.HttpMethod.GET,photoRoute).session(teacher.session))
            .andExpect(status().isNotFound());

        byte[] slides = zip("ppt/slides/slide1.xml",
            "<p:sld xmlns:p=\"urn:p\" xmlns:a=\"urn:a\"><a:t>Architecture and data validation</a:t></p:sld>");
        long syllabus = teacher.upload("/classes/"+classId+"/materials","syllabus.pptx",slides);
        byte[] project = zip("README.md","# Architecture\n\nThe service validates data before writing to the repository.");
        long firstProject = student.upload("/classes/"+classId+"/submissions","project.zip",project);
        long secondProject = second.upload("/projects","project.zip",project);
        long alternateProject = second.upload("/projects","alternate.zip",
            zip("README.md","# Alternate project\n\nThe alternate project batches records."));
        var ready = waitFor(second,"/projects",body -> body.size() == 2 &&
            java.util.stream.StreamSupport.stream(body.spliterator(),false).allMatch(item -> "READY".equals(item.path("status").asText())));
        assertEquals(alternateProject,ready.get(0).path("id").asLong());
        assertEquals(1,student.call("GET","/projects",null,200).size());
        teacher.call("GET","/projects",null,403);
        assertEquals(1,teacher.call("GET","/classes/"+classId+"/materials",null,200).size());
        teacher.call("GET","/materials/"+firstProject+"/preview",null,404);
        assertTrue(teacher.call("GET","/materials/"+syllabus+"/preview",null,200)
            .path("text").asText().contains("Architecture and data validation"));
        var settings = new java.util.HashMap<String,Object>(Map.of(
            "title","Architecture viva","opensAt",Instant.now().minusSeconds(60).toString(),
            "closesAt",Instant.now().plusSeconds(3600).toString(),"syllabusId",syllabus,
            "passMark",50,"initialSeconds",15,"capSeconds",60,"difficulty",3,"difficultyFloor",1,
            "criteria",List.of(Map.of("label","Architecture","description","Explain the approach","points",100))));
        settings.put("requiresProject",true);
        var evaluation = teacher.call("POST","/classes/"+classId+"/evaluations",settings,200);
        long eval = evaluation.path("id").asLong();
        teacher.call("POST","/evaluations/"+eval+"/publish",null,200);
        var start = Map.of("consent",true,"fullscreen",true,"voice",false);
        student.call("POST","/evaluations/"+eval+"/attempts",null,400);
        student.call("POST","/evaluations/"+eval+"/attempts",Map.of("projectId",secondProject),409);
        String first = prepare(student,eval,firstProject);
        String other = prepare(second,eval,secondProject);
        assertEquals(other,prepare(second,eval,alternateProject));
        teacher.call("GET",first+"/review/project",null,409);
        student.call("POST",first+"/start",start,200);
        second.call("POST",other+"/start",start,409);
        second.call("GET",first,null,404);
        var event = Map.of("key","first","kind","fullscreen_exit");
        student.call("POST",first+"/events",event,200);
        assertEquals(1,student.call("POST",first+"/events",event,200).path("incidents").asInt());
        student.call("POST",first+"/events",Map.of("key","second","kind","window_blur"),200);
        var closed = student.call("POST",first+"/events",Map.of("key","third","kind","page_hidden"),200);
        assertEquals("EVALUATED",closed.path("state").asText());
        assertEquals("focus_limit",closed.path("reason").asText());
        var review = teacher.call("GET",first+"/review",null,200);
        assertEquals("project.zip",review.path("project_label").asText());
        assertTrue(teacher.call("GET",first+"/review/project",null,200).path("text").asText()
            .contains("The service validates data"));
        second.call("GET",first+"/review/project",null,403);
        assertEquals(3,review.path("events").size());
        assertEquals(0,review.path("ai_mark").asInt());
        var mark = Map.of("mark",18,"version",review.path("version").asInt(),"reason","Teacher assessment");
        teacher.call("POST",first+"/finalize",mark,200);
        teacher.call("POST",first+"/finalize",mark,200);
        assertEquals(18,student.call("GET",first,null,200).path("final_mark").asInt());
        assertEquals(1,teacher.call("GET",first+"/review",null,200).path("revisions").size());
        String evaluations = "/classes/"+classId+"/evaluations";
        assertFalse(teacher.call("GET",evaluations,null,200).get(0).path("all_students_graded").asBoolean());
        second.call("POST",other+"/start",Map.of("consent",true,"fullscreen",true,"voice",true,"devices",true),200);
        var active = waitFor(second,other,body -> body.path("turn").path("status").asText().equals("READY"));
        long turn = active.path("turn").path("id").asLong();
        String turnPath = "/turns/"+turn;
        second.call("POST",turnPath+"/ready",null,200);
        second.call("POST",turnPath+"/recording/start",null,200);
        byte[] audio = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x46464952).putInt(38).putInt(0x45564157).putInt(0x20746d66)
            .putInt(16).putShort((short)1).putShort((short)1).putInt(16000).putInt(32000)
            .putShort((short)2).putShort((short)16).putInt(0x61746164).putInt(2).putShort((short)0).array();
        second.wav(turnPath+"/audio-parts/0",audio);
        second.wav(turnPath+"/audio-parts/0",audio);
        var reset = second.call("POST",turnPath+"/recording/reset?take=0", null,200);
        assertEquals(1,reset.path("turn").path("recording_take").asInt());
        assertEquals(0,reset.path("turn").path("next_part").asInt());
        second.call("POST",turnPath+"/recording/start",null,200);
        for (short value=0;value<4;value++) {
            ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).putShort(44,value);
            second.wav(turnPath+"/audio-parts/"+value+"?take=1",audio);
        }
        var liveTranscript = waitFor(second,other,body -> body.path("turn").path("live_transcript").asText().contains("validates"));
        assertEquals(4,liveTranscript.path("turn").path("next_part").asInt());
        String edited = "I checked the input and then wrote the result.";
        second.call("PUT",turnPath+"/draft?take=1",Map.of("answer",edited),200);
        long attemptId = active.path("id").asLong();
        db.sql("update attempt set heartbeat_at=? where id=?").params(System.currentTimeMillis()-13000,attemptId).update();
        var paused = second.call("POST",other+"/heartbeat",null,200);
        assertEquals("PAUSED",paused.path("state").asText());
        assertEquals(4,paused.path("turn").path("next_part").asInt());
        assertEquals(edited,paused.path("turn").path("answer_draft").asText());
        second.call("POST",other+"/resume",Map.of("fullscreen",true),200);
        second.call("POST",turnPath+"/ready",null,200);
        second.call("POST",turnPath+"/recording/stop?take=1",null,200);
        var closing = second.call("POST",other+"/end",Map.of("action","submit","take",1,"turnId",turn),200);
        assertEquals("submitted_early",closing.path("reason").asText());
        waitFor(second,other,body -> body.path("state").asText().equals("EVALUATED"));
        var graded = teacher.call("GET",other+"/review",null,200);
        assertEquals(100,graded.path("ai_mark").asInt());
        assertTrue(graded.path("turns").get(0).path("transcript").asText().contains("validates"));
        assertEquals(edited,graded.path("turns").get(0).path("answer_text").asText());
        assertEquals(1,graded.path("turns").get(0).path("audio_count").asInt());
        var audioRequest = mvc.perform(request(org.springframework.http.HttpMethod.GET,"/api"+turnPath+"/answer-audio")
            .session(teacher.session)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted())
            .andReturn();
        var recording = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(audioRequest))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        var pcm = ByteBuffer.wrap(recording).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(52,recording.length);
        assertEquals(8,pcm.getInt(40));
        for (int i=0;i<4;i++) assertEquals(i,pcm.getShort(44+i*2));
        assertEquals(0,db.sql("select count(*) from audio_part where turn_id=?").param(turn).query(Integer.class).single());
        assertFalse(student.call("GET",evaluations,null,200).get(0).path("all_students_graded").asBoolean());
        teacher.call("POST",other+"/finalize",Map.of("mark",100,"version",graded.path("version").asInt(),
            "reason","Teacher assessment"),200);
        for (var client : List.of(teacher,student,second)) {
            assertTrue(client.call("GET",evaluations,null,200).get(0).path("all_students_graded").asBoolean());
        }
        var anotherEval = teacher.call("POST","/classes/"+classId+"/evaluations",settings,200).path("id").asLong();
        teacher.call("POST","/evaluations/"+anotherEval+"/publish",null,200);
        String attemptToLeave = prepare(second,anotherEval,alternateProject);
        second.call("POST",attemptToLeave+"/start",start,200);
        var gaveUp = second.call("POST",attemptToLeave+"/end",Map.of("action","give_up"),200);
        assertEquals("gave_up",gaveUp.path("reason").asText());
        assertEquals("EVALUATED",gaveUp.path("state").asText());
        var alternateReview = teacher.call("GET",attemptToLeave+"/review",null,200);
        teacher.call("POST",attemptToLeave+"/finalize",Map.of("mark",0,"version",alternateReview.path("version").asInt(),
            "reason","Teacher assessment"),200);
        var incomplete = teacher.call("GET",evaluations,null,200).get(0);
        assertEquals(anotherEval,incomplete.path("id").asLong());
        assertFalse(incomplete.path("all_students_graded").asBoolean());
        assertTrue(teacher.call("GET",attemptToLeave+"/review/project",null,200).path("text").asText()
            .contains("The alternate project batches records"));
        assertFalse(teacher.call("GET",other+"/review/project",null,200).path("text").asText()
            .contains("The alternate project batches records"));

        settings.put("initialSeconds",45);
        settings.put("maxQuestions",2);
        long liveEval = teacher.call("POST","/classes/"+classId+"/evaluations",settings,200).path("id").asLong();
        assertEquals(2,teacher.call("GET","/evaluations/"+liveEval+"/draft",null,200).path("max_questions").asInt());
        settings.remove("maxQuestions");
        settings.put("initialSeconds",15);
        teacher.call("POST","/evaluations/"+liveEval+"/publish",null,200);
        String interview = prepare(second,liveEval,secondProject);
        doThrow(new LanguageModel.RateLimited(2500)).doCallRealMethod().when(languageModel)
            .question(anyString(),anyString(),anyString(),anyInt(),anyString());
        var live = second.call("POST",interview+"/start",Map.of(
            "consent",true,"fullscreen",true,"voice",true,"devices",true,"liveInterview",true),200);
        assertTrue(live.path("live_interview").asBoolean());
        assertTrue(live.path("running").asBoolean());
        var backingOff = waitFor(second,interview,body -> body.path("rate_limit_wait_ms").asLong() > 0);
        assertFalse(backingOff.path("stalled").asBoolean());
        assertFalse(backingOff.path("running").asBoolean());
        second.call("POST",interview+"/retry",null,200);
        assertTrue(second.call("GET",interview,null,200).path("rate_limit_wait_ms").asLong() > 0);
        second.call("POST",interview+"/end",Map.of("action","submit"),409);
        long priorTurn = 0;
        for (int position=1;position<=2;position++) {
            int expected = position;
            var view = waitFor(second,interview,body -> "READY".equals(body.path("turn").path("status").asText())
                && body.path("turn").path("position").asInt()==expected);
            assertFalse(view.has("rate_limit_wait_ms"));
            long question = view.path("turn").path("id").asLong();
            assertNotEquals(priorTurn,question);
            priorTurn = question;
            String questionPath = "/turns/"+question;
            assertTrue(view.path("running").asBoolean());
            second.call("POST",questionPath+"/recording/start",null,409);
            second.call("POST",questionPath+"/ready",null,200);
            second.call("POST",questionPath+"/recording/start",null,200);
            ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).putShort(44,(short)position);
            second.wav(questionPath+"/audio-parts/0",audio);
            second.call("POST",questionPath+"/finish",Map.of("take",0),200);
            var correction = waitFor(second,interview,body -> "REVIEW".equals(body.path("turn").path("status").asText()));
            assertTrue(correction.path("turn").path("has_answer_audio").asBoolean());
            second.call("PUT",questionPath+"/draft?take=0",Map.of("answer",edited+" Answer "+position),200);
            db.sql("update turn set review_until=0 where id=?").param(question).update();
            second.call("POST",interview+"/heartbeat",null,200);
        }
        var reachedQuestionLimit = waitFor(second,interview,body -> "AWAITING_END".equals(body.path("state").asText()));
        assertEquals("question_limit",reachedQuestionLimit.path("reason").asText());
        teacher.call("GET",interview+"/review",null,409);
        assertEquals("EVALUATED",second.call("POST",interview+"/end",Map.of("action","complete"),200).path("state").asText());
        var interviewReview = teacher.call("GET",interview+"/review",null,200).path("turns");
        assertEquals(2,interviewReview.size());
        assertNotEquals(interviewReview.get(0).path("answer_id").asText(),interviewReview.get(1).path("answer_id").asText());
        for (var item : interviewReview) {
            assertFalse(item.path("answer_submitted_at").asText().isBlank());
            assertTrue(item.path("answer_text").asText().startsWith(edited));
            assertEquals(1,item.path("audio_count").asInt());
        }

        long stoppedEval = teacher.call("POST","/classes/"+classId+"/evaluations",settings,200).path("id").asLong();
        String evaluationPath = "/evaluations/"+stoppedEval;
        teacher.call("POST",evaluationPath+"/publish",null,200);
        student.call("DELETE",classPath,null,403);
        otherTeacher.call("DELETE",classPath,null,404);
        teacher.call("DELETE",classPath,null,409);
        for (long openEvaluation : List.of(eval,anotherEval,liveEval)) {
            teacher.call("POST","/evaluations/"+openEvaluation+"/stop",null,200);
        }
        teacher.call("DELETE",classPath,null,409);
        student.call("DELETE","/projects/"+secondProject,null,404);
        teacher.call("DELETE","/projects/"+secondProject,null,403);
        second.call("DELETE","/projects/"+secondProject,null,200);
        assertEquals(alternateProject,second.call("GET","/projects",null,200).get(0).path("id").asLong());
        assertEquals(1,second.call("GET","/projects",null,200).size());
        assertTrue(teacher.call("GET",other+"/review/project",null,200).path("text").asText()
            .contains("The service validates data"));
        second.call("POST",evaluationPath+"/attempts",Map.of("projectId",secondProject),409);
        String activeAttempt = prepare(second,stoppedEval,alternateProject);
        String setupAttempt = prepare(student,stoppedEval,firstProject);
        second.call("POST",activeAttempt+"/start",Map.of("consent",true,"fullscreen",true,"devices",true),200);
        var stopTurn = waitFor(second,activeAttempt,body -> "READY".equals(body.path("turn").path("status").asText()));
        String stopTurnPath = "/turns/"+stopTurn.path("turn").path("id").asLong();
        second.call("POST",stopTurnPath+"/ready",null,200);
        second.call("POST",stopTurnPath+"/recording/start",null,200);
        second.wav(stopTurnPath+"/audio-parts/0",audio);
        db.sql("update evaluation set closes_at=now()-interval '1 second' where id=?").param(stoppedEval).update();
        teacher.call("DELETE",classPath,null,409);
        var expiredWithLiveAttempt = java.util.stream.StreamSupport.stream(
            teacher.call("GET",evaluations,null,200).spliterator(),false)
            .filter(row -> row.path("id").asLong() == stoppedEval).findFirst().orElseThrow();
        assertFalse(expiredWithLiveAttempt.path("accepting").asBoolean());
        assertTrue(expiredWithLiveAttempt.path("can_stop").asBoolean());
        admin.call("POST",evaluationPath+"/stop",null,403);
        teacher.call("POST",evaluationPath+"/stop",null,200);
        teacher.call("POST",evaluationPath+"/stop",null,200);
        student.call("POST",setupAttempt+"/start",start,409);
        assertFalse(student.call("GET",setupAttempt,null,200).path("accepting").asBoolean());
        var stopped = waitFor(second,activeAttempt,body -> "EVALUATED".equals(body.path("state").asText()));
        assertEquals("evaluation_stopped",stopped.path("reason").asText());
        assertEquals(1,teacher.call("GET",activeAttempt+"/review",null,200)
            .path("turns").get(0).path("audio_count").asInt());

        long timed = teacher.call("POST",evaluations,settings,200).path("id").asLong();
        teacher.call("POST","/evaluations/"+timed+"/publish",null,200);
        String timedAttempt = prepare(second,timed,alternateProject);
        var started = second.call("POST",timedAttempt+"/start",Map.of(
            "consent",true,"fullscreen",true,"devices",true,"liveInterview",true),200);
        var readingQuestion = waitFor(second,timedAttempt,body -> "READY".equals(body.path("turn").path("status").asText()));
        assertTrue(readingQuestion.path("running").asBoolean());
        assertTrue(readingQuestion.path("remaining_ms").asLong() < started.path("remaining_ms").asLong());
        db.sql("update attempt set clock_at=? where id=?").params(System.currentTimeMillis()-16_000,started.path("id").asLong()).update();
        var extended = second.call("POST",timedAttempt+"/heartbeat",null,200);
        assertEquals("EXTENDED",extended.path("state").asText());
        assertEquals(readingQuestion.path("turn").path("id"),extended.path("turn").path("id"));
        db.sql("update attempt set clock_at=? where id=?").params(System.currentTimeMillis()-61_000,started.path("id").asLong()).update();
        var timeLimit = second.call("POST",timedAttempt+"/heartbeat",null,200);
        assertEquals("EVALUATED",timeLimit.path("state").asText());
        assertEquals("time_limit",timeLimit.path("reason").asText());
        assertFalse(timeLimit.path("running").asBoolean());
        teacher.call("POST","/evaluations/"+timed+"/stop",null,200);

        var studentHistory = student.call("GET","/history",null,200);
        assertEquals(1,studentHistory.size());
        assertEquals(first,"/attempts/"+studentHistory.get(0).path("id").asLong());
        assertEquals(classId,studentHistory.get(0).path("class_id").asLong());
        assertFalse(studentHistory.get(0).path("started_at").asText().isBlank());
        var secondHistory = second.call("GET","/history",null,200);
        assertEquals(5,secondHistory.size());
        assertEquals(timedAttempt,"/attempts/"+secondHistory.get(0).path("id").asLong());
        assertTrue(secondHistory.get(0).path("final_mark").isNull());
        var results = teacher.call("GET","/results",null,200);
        assertEquals(3,results.size());
        assertEquals(classId,results.get(0).path("class_id").asLong());
        assertEquals("Software engineering",results.get(0).path("class_name").asText());
        assertEquals(18,student.call("GET","/results",null,200).get(0).path("final_mark").asInt());
        assertEquals(2,second.call("GET","/results",null,200).size());
        assertEquals(6,teacher.call("GET","/history",null,200).size());
        assertEquals(0,otherTeacher.call("GET","/results",null,200).size());
        assertEquals(0,otherTeacher.call("GET","/history",null,200).size());
        admin.call("GET","/history",null,403);

        settings.put("opensAt",Instant.now().plusSeconds(3600).toString());
        settings.put("closesAt",Instant.now().plusSeconds(7200).toString());
        long scheduled = teacher.call("POST",evaluations,settings,200).path("id").asLong();
        teacher.call("POST","/evaluations/"+scheduled+"/publish",null,200);
        teacher.call("DELETE",classPath,null,200);
        for (var client : List.of(teacher,student,second)) {
            assertEquals(0,client.call("GET","/classes",null,200).size());
            client.call("GET",classPath,null,404);
        }
        student.call("POST","/classes/join",Map.of("code",room.path("code").asText()),404);
        teacher.call("GET",evaluations,null,404);
        teacher.call("POST","/evaluations/"+scheduled+"/publish",null,404);
        teacher.call("GET",first+"/review",null,404);
        student.call("GET",first,null,404);
        assertEquals(0,teacher.call("GET","/history",null,200).size());
        assertEquals(0,student.call("GET","/results",null,200).size());
        assertEquals(1,student.call("GET","/projects",null,200).size());
    }

    private JsonNode waitFor(Client client,String path,Predicate<JsonNode> ready) throws Exception {
        long deadline = System.currentTimeMillis()+10000;
        JsonNode response = null;
        while (System.currentTimeMillis()<deadline) {
            response = client.call("GET",path,null,200);
            if (ready.test(response)) return response;
            Thread.sleep(150);
        }
        return fail("Timed out waiting for " + path + " " + response);
    }

    private byte[] zip(String name,String content) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    private String prepare(Client student,long evaluation,long project) throws Exception {
        return "/attempts/"+student.call("POST","/evaluations/"+evaluation+"/attempts",Map.of("projectId",project),200)
            .path("id").asLong();
    }

    private Client account(Client admin,String name,String role) throws Exception {
        String email = name + "@college.example";
        var result = admin.call("POST","/admin/accounts",Map.of("email",email,"name",name,"role",role),200);
        var client = new Client();
        var password = "sample-student-password";
        client.session();
        client.call("POST","/auth/activate",Map.of("email",email,"code",result.path("code").asText(),"password",password),200);
        client.login(email,password);
        return client;
    }

    private class Client {
        private final MockHttpSession session = new MockHttpSession();
        private String csrf;

        void session() throws Exception {
            csrf = call("GET","/session",null,200).path("csrf").asText();
        }

        void login(String email,String password) throws Exception {
            session();
            call("POST","/auth/login",Map.of("email",email,"password",password),200);
            session();
        }

        JsonNode profile(String choice,String avatar,MockMultipartFile photo,int code) throws Exception {
            var builder = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart(org.springframework.http.HttpMethod.PUT,"/api/profile");
            if (photo != null) builder.file(photo);
            if (avatar != null) builder.param("avatarId",avatar);
            var result = mvc.perform(builder.param("choice",choice).session(session).header("X-CSRF-Token",csrf))
                .andExpect(status().is(code)).andReturn().getResponse();
            String response = result.getContentAsString();
            return response.isBlank() ? json.nullNode() : json.readTree(response);
        }

        long upload(String path,String name,byte[] content) throws Exception {
            var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/api"+path)
                .file(new MockMultipartFile("file",name,"application/octet-stream",content))
                .session(session).header("X-CSRF-Token",csrf)).andExpect(status().isOk()).andReturn();
            return json.readTree(result.getResponse().getContentAsString()).path("id").asLong();
        }

        void wav(String path,byte[] bytes) throws Exception {
            mvc.perform(request(org.springframework.http.HttpMethod.PUT,"/api"+path).contentType("audio/wav")
                .content(bytes).session(session).header("X-CSRF-Token",csrf)).andExpect(status().isOk());
        }

        JsonNode call(String method,String path,Object body,int code) throws Exception {
            MockHttpServletRequestBuilder builder = request(org.springframework.http.HttpMethod.valueOf(method),"/api"+path).session(session);
            if (csrf != null) builder.header("X-CSRF-Token",csrf);
            if (body != null) builder.contentType("application/json").content(json.writeValueAsBytes(body));
            String response = mvc.perform(builder).andExpect(status().is(code)).andReturn().getResponse().getContentAsString();
            return response.isBlank() ? json.nullNode() : json.readTree(response);
        }
    }
}
