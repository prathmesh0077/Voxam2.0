package dev.voxam.materials;

import org.springframework.context.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
class WorkerSchedulers {
    @Bean
    ThreadPoolTaskScheduler materialScheduler() {
        return scheduler("voxam-material-");
    }
    @Bean
    ThreadPoolTaskScheduler examScheduler() {
        return scheduler("voxam-exam-");
    }
    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        return scheduler("voxam-clock-");
    }
    private ThreadPoolTaskScheduler scheduler(String name) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix(name);
        return scheduler;
    }
}
