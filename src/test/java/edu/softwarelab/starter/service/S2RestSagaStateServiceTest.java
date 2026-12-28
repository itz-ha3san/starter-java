package edu.softwarelab.starter.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import org.junit.jupiter.api.Test;

class S2RestSagaStateServiceTest {

    @Test
    void recordUnknownSkipsDuplicateConsecutiveUnknownEvent() {
        TransferRepository transfers = mock(TransferRepository.class);
        SagaCommandService commands = mock(SagaCommandService.class);
        S2RestSagaStateService service = new S2RestSagaStateService(transfers, commands, new ObjectMapper());
        UUID transferId = UUID.randomUUID();
        String existingPayload =
                "{\"transport\":\"S2_REST\",\"operation\":\"CAPTURE\",\"reason\":\"TIMEOUT\",\"financial_effect_final\":false}";
        when(transfers.findEvents(transferId, null, 1)).thenReturn(List.of(
                new TransferEvent(UUID.randomUUID(), transferId, TransferEventType.S2_RESULT_UNKNOWN,
                        existingPayload, OffsetDateTime.now(ZoneOffset.UTC))));

        service.recordUnknown(transferId, "CAPTURE", "TIMEOUT");

        verify(transfers, never()).saveEvent(any());
    }

    @Test
    void recordUnknownWritesEventWhenReasonOrOperationChanges() {
        TransferRepository transfers = mock(TransferRepository.class);
        SagaCommandService commands = mock(SagaCommandService.class);
        S2RestSagaStateService service = new S2RestSagaStateService(transfers, commands, new ObjectMapper());
        UUID transferId = UUID.randomUUID();
        String existingPayload =
                "{\"transport\":\"S2_REST\",\"operation\":\"CAPTURE\",\"reason\":\"TIMEOUT\",\"financial_effect_final\":false}";
        when(transfers.findEvents(transferId, null, 1)).thenReturn(List.of(
                new TransferEvent(UUID.randomUUID(), transferId, TransferEventType.S2_RESULT_UNKNOWN,
                        existingPayload, OffsetDateTime.now(ZoneOffset.UTC))));

        service.recordUnknown(transferId, "RELEASE", "TIMEOUT");

        verify(transfers).saveEvent(any());
    }
}
