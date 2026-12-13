package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.TransferRepository;
import org.junit.jupiter.api.Test;

class TransferSagaStepServiceTest {
    @Test
    void delegatesHoldStartToRestReservationWhenExplicitlyEnabled() {
        TransferRepository transfers = mock(TransferRepository.class);
        S2CommandPublisher kafkaCommands = mock(S2CommandPublisher.class);
        S2HoldReservationService restReservations = mock(S2HoldReservationService.class);
        UUID transferId = UUID.randomUUID();
        when(restReservations.reserve(transferId)).thenReturn(true);

        TransferSagaStepService service = new TransferSagaStepService(
                transfers, kafkaCommands, new ObjectMapper(), restReservations, true);

        assertTrue(service.startHold(transferId));

        verify(restReservations).reserve(transferId);
        verifyNoInteractions(transfers, kafkaCommands);
    }
}
