package edu.softwarelab.starter.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

class HealthControllerTest {

    @Test
    void livenessDoesNotDependOnDatabaseOrKafka() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        HealthController controller = new HealthController(jdbcTemplate);

        assertEquals(Map.of("status", "ok"), controller.health());
    }

    @Test
    void readinessChecksOnlyS3DatabaseAndSucceedsWithoutKafka() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
        HealthController controller = new HealthController(jdbcTemplate);

        var response = controller.ready();

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("ok", response.getBody().get("status"));
        @SuppressWarnings("unchecked")
        Map<String, String> dependencies =
                (Map<String, String>) response.getBody().get("dependencies");
        assertEquals(Map.of("db", "up"), dependencies);
        assertFalse(dependencies.containsKey("kafka"));
    }

    @Test
    void readinessFailsWhenS3DurableDatabaseIsUnavailable() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject("SELECT 1", Integer.class))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));
        HealthController controller = new HealthController(jdbcTemplate);

        var response = controller.ready();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("degraded", response.getBody().get("status"));
    }
}
