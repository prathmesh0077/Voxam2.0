package dev.voxam;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@SpringBootApplication
@EnableScheduling
@Controller
public class Voxam {
    public static void main(String[] args) {
        SpringApplication.run(Voxam.class, args);
    }

    @GetMapping({"/", "/index.html", "/login", "/activate", "/classes", "/classes/{id}", "/attempts/{id}",
        "/projects", "/results", "/history", "/reviews/{id}", "/admin", "/account"})
    public ResponseEntity<Resource> application() {
        // The HTML points to assets whose names change with each build.
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.TEXT_HTML)
            .body(new ClassPathResource("static/index.html"));
    }
}
