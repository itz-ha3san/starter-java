package edu.softwarelab.starter.api;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Liveness and readiness probes for the S3 process.
 *
 * <p>Liveness reports whether the process can serve HTTP. Readiness checks only
 * S3's own durable PostgreSQL store. Downstream providers and Kafka are
 * deliberately excluded: their outages degrade dependent capabilities, not
 * the lifecycle of this service.
 */
@RestController
public class HealthController {
    private static final Logger log = LoggerFactory.getLogger(HealthController.class);
    private final JdbcTemplate jdbcTemplate;

    public HealthController(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @GetMapping(value = "/ready", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> ready() {
        Map<String, String> dependencies = new LinkedHashMap<>();
        boolean databaseReady;
        try {
            Integer one = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            databaseReady = Integer.valueOf(1).equals(one);
        } catch (Exception ex) {
            log.warn("S3 readiness database check failed exception_type={}",
                    ex.getClass().getSimpleName());
            databaseReady = false;
        }
        dependencies.put("db", databaseReady ? "up" : "down");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", databaseReady ? "ok" : "degraded");
        body.put("dependencies", dependencies);
        return databaseReady
                ? ResponseEntity.ok(body)
                : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }
}
