package com.lan4jn.file;

import com.lan4jn.file.config.SqliteStorageStartupLease;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class FileManagerApplication {

    public static void main(String[] args) {
        // Use the deployment's ENV_FILE to select an additional Spring profile.
        String envFile = System.getenv("ENV_FILE");
        SpringApplication app = new SpringApplication(FileManagerApplication.class);
        app.addInitializers(new SqliteStorageStartupLease());
        if (envFile != null && !envFile.isEmpty()) {
            app.setAdditionalProfiles(envFile);
            System.out.println("[FileManager] Active profile set to: " + envFile);
        }
        app.run(args);
    }
}
