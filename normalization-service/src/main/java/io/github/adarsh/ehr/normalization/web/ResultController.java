package io.github.adarsh.ehr.normalization.web;

import io.github.adarsh.ehr.common.web.ApiIdentityFilter;
import io.github.adarsh.ehr.normalization.service.NormalizationService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/results")
public class ResultController {
    private final NormalizationService service;

    public ResultController(NormalizationService service) {
        this.service = service;
    }

    @GetMapping("/{jobId}")
    public ResultResponse get(@PathVariable UUID jobId, HttpServletRequest request) {
        return service.result(jobId, (String) request.getAttribute(ApiIdentityFilter.CLIENT_ID));
    }
}
