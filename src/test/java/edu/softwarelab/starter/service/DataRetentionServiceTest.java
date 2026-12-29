package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class DataRetentionServiceTest {

    @Test
    void skipsCleanupWhenDisabled() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        DataRetentionService service = new DataRetentionService(jdbc, false, 14, 30, 500);

        DataRetentionService.RetentionCleanupResult result = service.cleanupExpiredRows();

        assertEquals(0, result.deletedOutboxRows());
        assertEquals(0, result.deletedProcessedMessageRows());
        verifyNoInteractions(jdbc);
    }

    @Test
    void deletesOnlyPublishedOutboxAndTerminalProcessedMessagesInBoundedBatches() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(contains("DELETE FROM outbox_messages"), eq(14), eq(250))).thenReturn(12);
        when(jdbc.update(contains("DELETE FROM processed_messages"), eq(30), eq(250))).thenReturn(7);

        DataRetentionService service = new DataRetentionService(jdbc, true, 14, 30, 250);
        DataRetentionService.RetentionCleanupResult result = service.cleanupExpiredRows();

        assertEquals(12, result.deletedOutboxRows());
        assertEquals(7, result.deletedProcessedMessageRows());
        verify(jdbc).update(contains("status = 'PUBLISHED'"), eq(14), eq(250));
        verify(jdbc).update(contains("t.status IN ('SETTLED', 'FAILED', 'REVERSED', 'RISK_REJECTED')"), eq(30), eq(250));
    }

    @Test
    void rejectsInvalidRetentionSettings() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        assertThrows(IllegalArgumentException.class, () -> new DataRetentionService(jdbc, true, 0, 30, 500));
        assertThrows(IllegalArgumentException.class, () -> new DataRetentionService(jdbc, true, 14, 0, 500));
        assertThrows(IllegalArgumentException.class, () -> new DataRetentionService(jdbc, true, 14, 30, 0));
        assertThrows(IllegalArgumentException.class, () -> new DataRetentionService(jdbc, true, 14, 30, 10_001));
    }
}
