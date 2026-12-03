package io.github.adarsh.ehr.normalization;

import io.github.adarsh.ehr.common.messaging.MessagingConfiguration;
import io.github.adarsh.ehr.common.web.ApiSecurityConfiguration;
import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import({MessagingConfiguration.class, ApiSecurityConfiguration.class})
public class NormalizationApplication {
    public static void main(String[] args) {
        SpringApplication.run(NormalizationApplication.class, args);
    }

    @Bean
    Clock normalizationClock() {
        return Clock.systemUTC();
    }
}
