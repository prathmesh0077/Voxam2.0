package dev.voxam;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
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

    @GetMapping({"/login", "/activate", "/classes", "/classes/{id}", "/attempts/{id}", "/admin", "/account"})
    public String application() {
        return "forward:/index.html";
    }
}
