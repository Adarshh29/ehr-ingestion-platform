package io.github.adarsh.ehr.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ApiSecurityConfiguration {
    @Bean
    public FilterRegistrationBean<ApiIdentityFilter> apiIdentityFilter(ObjectMapper mapper,
            @Value("${ehr.api-keys:}") String apiKeys,
            @Value("${ehr.max-request-bytes:131072}") int maxRequestBytes) {
        var registration = new FilterRegistrationBean<>(new ApiIdentityFilter(mapper, apiKeys, maxRequestBytes));
        registration.addUrlPatterns("/v1/*");
        registration.setOrder(-100);
        return registration;
    }
}
