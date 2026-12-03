package io.github.adarsh.ehr.intake;

import io.github.adarsh.ehr.common.messaging.MessagingConfiguration;
import io.github.adarsh.ehr.common.web.ApiSecurityConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import({MessagingConfiguration.class, ApiSecurityConfiguration.class})
public class IntakeApplication {
    public static void main(String[] args) {
        SpringApplication.run(IntakeApplication.class, args);
    }
}
