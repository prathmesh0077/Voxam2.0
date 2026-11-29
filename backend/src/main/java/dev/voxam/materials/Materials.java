package dev.voxam.materials;

import dev.voxam.Api.User;
import dev.voxam.classes.Classroom;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static dev.voxam.Api.*;

@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
@RestController
@RequestMapping("/api")
public class Materials {
    private static final Logger LOG = LoggerFactory.getLogger(Materials.class);
    private static final int MAX = 50 * 1024 * 1024;
    private static final Pattern REPO = Pattern.compile("https://github\\.com/([a-zA-Z0-9][a-zA-Z0-9-]{0,38}/[a-zA-Z0-9_.-]{1,100})/?");
    private static final List<String> CONTEXT_ORDER = List.of("summary", "architecture", "documentation", "functions",
        "classes", "dependencies", "algorithms", "project-structure");

    private final JdbcClient db;
    private final Classroom classrooms;
    private final Path root;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    public Materials(JdbcClient db, Classroom classrooms, com.fasterxml.jackson.databind.ObjectMapper json,
                     @Value("${VOXAM_DATA_DIR:.voxam}") String root) {
        this.db = db;
        this.classrooms = classrooms;
        this.json = json;
        this.root = Path.of(root).toAbsolutePath();
    }

    @PostConstruct
    void initialize() throws IOException {
        Files.createDirectories(root);
        Files.setPosixFilePermissions(root, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        try (var script = new ClassPathResource("extraction/extract.py").getInputStream()) {
            Files.copy(script, root.resolve("extract.py"), StandardCopyOption.REPLACE_EXISTING);
        }
        db.sql("update material set status='PENDING' where status='PROCESSING'").update();
    }

    @GetMapping("/classes/{id}/materials")
    List<Map<String, Object>> list(@PathVariable long id, HttpServletRequest request) {
        User who = user(request);
        classrooms.access(id, who);
        return db.sql("""
            select id,kind,label,digest,revision,status,error,created_at from material
            where class_id=? and kind='SYLLABUS' order by id desc
            """).param(id).query().listOfRows();
    }

    @GetMapping("/projects")
    List<Map<String, Object>> projects(HttpServletRequest request) {
        var student = user(request, "STUDENT");
        return db.sql("""
            select id,label,revision,status,error,created_at from material
            where owner_id=? and kind='PROJECT' and deleted_at is null order by id desc
            """).param(student.id()).query().listOfRows();
    }

    @DeleteMapping("/projects/{id}")
    void deleteProject(@PathVariable long id, HttpServletRequest request) {
        var student = user(request, "STUDENT");
        if (db.sql("""
            update material set deleted_at=coalesce(deleted_at,now())
            where id=? and owner_id=? and kind='PROJECT'
            """).params(id,student.id()).update() == 0) throw missing();
    }

    @PostMapping("/classes/{id}/submissions")
    Map<String, Long> submit(@PathVariable long id, @RequestParam(required=false) MultipartFile file,
                             @RequestParam(required=false) String url, HttpServletRequest request) throws IOException {
        classrooms.access(id, user(request, "STUDENT"));
        return submit(file, url, request);
    }

    @PostMapping("/projects")
    Map<String, Long> submit(@RequestParam(required=false) MultipartFile file,
                             @RequestParam(required=false) String url, HttpServletRequest request) throws IOException {
        User who = user(request, "STUDENT");
        if ((file == null) == (url == null || url.isBlank())) throw bad("Choose one ZIP or public GitHub URL.");
        if (file != null) return upload(null, who, "PROJECT", file, Set.of("zip"));
        var match = REPO.matcher(url.strip());
        if (!match.matches()) throw bad("Enter a public github.com owner/repository URL.");
        String repo = match.group(1).replaceFirst("\\.git$", "");
        if (repo.endsWith("/.") || repo.endsWith("/..") || repo.endsWith("/")) throw bad("Invalid repository name.");
        return Map.of("id", insert(null, who, "PROJECT", repo, token(20), repo));
    }

    @PostMapping("/classes/{id}/materials")
    Map<String, Long> syllabus(@PathVariable long id, @RequestParam MultipartFile file, HttpServletRequest request)
        throws IOException {
        User who = user(request, "TEACHER");
        classrooms.access(id, who);
        return upload(id, who, "SYLLABUS", file, Set.of("pdf", "pptx"));
    }

    @GetMapping("/materials/{id}/preview")
    Map<String, String> preview(@PathVariable long id, HttpServletRequest request) throws IOException {
        User who = user(request,"TEACHER","ADMIN");
        var row = db.sql("select * from material where id=? and kind='SYLLABUS' and status='READY'").param(id).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> missing());
        classrooms.access((Long) row.get("class_id"), who);
        return Map.of("text", context(row, 8000, ""));
    }

    public Path path(String key) {
        if (!key.matches("[a-f0-9]{40}")) throw missing();
        return root.resolve(key);
    }

    private Map<String, Long> upload(Long id, User who, String kind, MultipartFile file, Set<String> allowed)
        throws IOException {
        String name = Optional.ofNullable(file.getOriginalFilename()).orElse("").replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.length() > 220 || !allowed.contains(extension(name)) || file.isEmpty() || file.getSize() > MAX) {
            throw bad("Choose a supported nonempty file up to 50 MiB.");
        }
        String key = token(20);
        Path folder = Files.createDirectory(path(key));
        try (var input = file.getInputStream()) {
            Files.copy(input, folder.resolve("input"));
        }
        return Map.of("id", insert(id, who, kind, name, key, null));
    }

    private long insert(Long id, User who, String kind, String name, String key, String repo) {
        return db.sql("""
            insert into material(class_id,owner_id,kind,label,storage_key,github_repo)
            values (:class,:owner,:kind,:label,:key,:repo) returning id
            """).param("class",id).param("owner",who.id()).param("kind",kind).param("label",name)
            .param("key",key).param("repo",repo).query(Long.class).single();
    }

    @Scheduled(fixedDelay=2000, scheduler="materialScheduler")
    void processNext() {
        var work = db.sql("""
            update material set status='PROCESSING' where id=(
              select id from material where status='PENDING' and deleted_at is null order by id limit 1 for update skip locked)
            returning id,kind,label,storage_key,github_repo,revision
            """).query().listOfRows().stream().findFirst();
        if (work.isEmpty()) return;
        var row = work.get();
        long id = (Long) row.get("id");
        Path folder = path((String) row.get("storage_key"));
        try {
            Files.createDirectories(folder);
            Path input = folder.resolve("input");
            if (row.get("github_repo") instanceof String repo && !Files.exists(input)) fetch(id, repo, input, row);
            String format = row.get("kind").equals("PROJECT") ? "zip" : extension((String) row.get("label"));
            extract(folder, format);
            db.sql("update material set status='READY',digest=? where id=?")
                .params(digest(Files.readAllBytes(input)), id).update();
            LOG.info("material_ready id={}", id);
        } catch (Exception e) {
            String detail = e instanceof AnalysisFailure ? e.getMessage()
                : "Analysis failed. Check the file and retry with a new upload.";
            db.sql("update material set status='FAILED',error=? where id=?").params(detail, id).update();
            LOG.warn("material_failed id={} type={}", id, e.getClass().getSimpleName());
        }
    }

    private void fetch(long id, String repo, Path input, Map<String, Object> row) throws Exception {
        String sha = (String) row.get("revision");
        if (sha == null) {
            var metadata = json.readTree(download("https://api.github.com/repos/" + repo, 100_000));
            if (metadata.path("private").asBoolean(true)) throw new AnalysisFailure("Only public repositories are supported.");
            String branch = metadata.path("default_branch").asText();
            if (!branch.matches("[a-zA-Z0-9_./-]{1,150}") || branch.contains("..")) {
                throw new AnalysisFailure("Upload a ZIP for this branch name.");
            }
            sha = json.readTree(download("https://api.github.com/repos/" + repo + "/commits/" + branch, 2_000_000))
                .path("sha").asText();
            if (!sha.matches("[a-f0-9]{40}")) throw new AnalysisFailure("Could not resolve the public repository.");
            db.sql("update material set revision=? where id=?").params(sha, id).update();
        }
        Path staged = input.resolveSibling("download");
        Files.write(staged, download("https://codeload.github.com/" + repo + "/zip/" + sha, MAX));
        Files.move(staged, input, StandardCopyOption.ATOMIC_MOVE);
    }

    private byte[] download(String url, int limit) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
            .header("User-Agent", "Voxam-local").build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofPublisher());
        if (response.statusCode() != 200) {
            response.body().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.cancel(); }
                public void onNext(List<java.nio.ByteBuffer> buffers) {}
                public void onError(Throwable e) {}
                public void onComplete() {}
            });
            throw new AnalysisFailure("GitHub did not return a public archive. Try a ZIP upload.");
        }
        var body = new java.io.ByteArrayOutputStream();
        var done = new java.util.concurrent.CompletableFuture<byte[]>();
        var subscription = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Flow.Subscription>();
        response.body().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
            public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
                subscription.set(value);
                value.request(1);
            }
            public void onNext(List<java.nio.ByteBuffer> buffers) {
                for (var buffer : buffers) {
                    if (buffer.remaining() > limit - body.size()) {
                        subscription.get().cancel();
                        done.completeExceptionally(new AnalysisFailure("GitHub response exceeds its size limit."));
                        return;
                    }
                    byte[] chunk = new byte[buffer.remaining()];
                    buffer.get(chunk);
                    body.writeBytes(chunk);
                }
                subscription.get().request(1);
            }
            public void onError(Throwable e) { done.completeExceptionally(e); }
            public void onComplete() { done.complete(body.toByteArray()); }
        });
        try {
            return done.get(25, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof AnalysisFailure failure) throw failure;
            throw e;
        } finally {
            var active = subscription.get();
            if (active != null) active.cancel();
        }
    }

    private void extract(Path folder, String format) throws Exception {
        List<String> command = new ArrayList<>(List.of("prlimit", "--as=1073741824", "--cpu=60", "--fsize=33554432",
            "bwrap", "--unshare-all", "--die-with-parent", "--clearenv", "--setenv", "PATH", "/usr/bin",
            "--setenv", "LANG", "C.UTF-8", "--ro-bind", "/usr", "/usr", "--dev", "/dev", "--tmpfs", "/tmp"));
        for (String library : List.of("/lib", "/lib64", "/etc/fonts")) {
            if (Files.exists(Path.of(library))) command.addAll(List.of("--ro-bind", library, library));
        }
        command.addAll(List.of("--bind", folder.toString(), "/job", "--ro-bind", root.resolve("extract.py").toString(),
            "/extract.py", "--chdir", "/job", "/usr/bin/python3", "-I", "-B", "/extract.py", format));
        Path log = folder.resolve("processing.log");
        Process worker;
        try {
            worker = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        } catch (IOException e) {
            throw new AnalysisFailure("The local extraction sandbox is unavailable. Check bubblewrap and prlimit.");
        }
        if (!worker.waitFor(120, TimeUnit.SECONDS)) {
            worker.destroyForcibly();
            throw new AnalysisFailure("The material exceeded the extraction time limit.");
        }
        if (worker.exitValue() != 0) {
            String message;
            try (var reader = Files.newBufferedReader(log)) {
                message = reader.readLine();
            }
            if (message != null && message.startsWith("bwrap:")) {
                throw new AnalysisFailure("The local extraction sandbox could not start. Check user namespace support.");
            }
            throw new AnalysisFailure(message == null || message.length() > 240
                ? "The material could not be read." : message);
        }
        Files.deleteIfExists(log);
    }

    public String context(Map<String, Object> row, int budget, String topic) throws IOException {
        Path folder = path((String) row.get("storage_key"));
        if (row.get("kind").equals("SYLLABUS")) return prioritize(Files.readString(folder.resolve("syllabus.txt")), budget, topic);
        StringBuilder result = new StringBuilder();
        for (String entry : CONTEXT_ORDER) {
            int limit = Math.min(budget - result.length(), budget / 7);
            if (limit <= 50) break;
            result.append(entry).append(".txt\n").append(prioritize(
                Files.readString(folder.resolve(entry + ".txt")), limit - 30, topic)).append("\n\n");
        }
        return result.toString();
    }

    public String projectText(String storageKey) throws IOException {
        Path folder = path(storageKey);
        var text = new StringJoiner("\n\n");
        for (String entry : CONTEXT_ORDER) {
            text.add(entry + ".txt\n" + Files.readString(folder.resolve(entry + ".txt")));
        }
        return text.toString();
    }

    private static String prioritize(String text, int limit, String topic) {
        if (text.length() <= limit) return text;
        var terms = Arrays.stream(topic.toLowerCase(Locale.ROOT).split("[^a-z0-9]+"))
            .filter(term -> term.length() >= 4).distinct().limit(15).toList();
        var sections = new ArrayList<>(List.of(text.split("\\n\\n")));
        sections.sort(Comparator.comparingLong((String section) -> terms.stream()
            .filter(section.toLowerCase(Locale.ROOT)::contains).count()).reversed());
        var excerpt = new StringBuilder();
        for (String section : sections) {
            if (section.length() + excerpt.length() + 25 <= limit) excerpt.append(section).append("\n\n");
        }
        if (excerpt.isEmpty()) excerpt.append(sections.getFirst(), 0, Math.min(limit - 25, sections.getFirst().length()));
        return excerpt + "\n[context shortened]";
    }

    private static String extension(String name) {
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private static final class AnalysisFailure extends IOException {
        AnalysisFailure(String message) { super(message); }
    }
}
