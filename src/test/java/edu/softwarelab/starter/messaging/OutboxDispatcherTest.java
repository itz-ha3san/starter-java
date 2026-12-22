package edu.softwarelab.starter.messaging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import edu.softwarelab.starter.domain.OutboxMessage;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient;
import edu.softwarelab.starter.service.S4RiskAssessmentService;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;

class OutboxDispatcherTest {

    @Test
    void dispatchesS4RowsInBoundedParallelWorkersWithoutOverclaiming() throws Exception {
        OutboxRepository repository = mock(OutboxRepository.class);
        KafkaTemplate<String, MessageEnvelope> kafkaTemplate = mock(KafkaTemplate.class);
        S4RiskAssessmentClient s4Client = mock(S4RiskAssessmentClient.class);
        S4RiskAssessmentService s4Service = mock(S4RiskAssessmentService.class);

        int concurrency = 3;
        List<OutboxMessage> batch = List.of(
                outboxMessage(UUID.randomUUID()),
                outboxMessage(UUID.randomUUID()),
                outboxMessage(UUID.randomUUID()));
        when(repository.claimBatchForTopic(
                concurrency, S4RiskAssessmentClient.OUTBOX_TOPIC))
                .thenReturn(batch, List.of());
        when(repository.markDispatchStarted(any(UUID.class), anyInt()))
                .thenReturn(true);

        CountDownLatch started = new CountDownLatch(concurrency);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch published = new CountDownLatch(concurrency);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximumActive = new AtomicInteger();

        when(s4Client.assess(
                any(S4RiskAssessmentClient.RiskAssessmentRequest.class),
                any(UUID.class), anyString())).thenAnswer(invocation -> {
                    S4RiskAssessmentClient.RiskAssessmentRequest request =
                            invocation.getArgument(0);
                    int current = active.incrementAndGet();
                    maximumActive.accumulateAndGet(current, Math::max);
                    started.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting for the test to release S4 workers");
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("S4 worker was interrupted by the test", ex);
                    } finally {
                        active.decrementAndGet();
                    }
                    return new S4RiskAssessmentClient.RiskAssessment(
                            UUID.randomUUID(),
                            request.transaction_id(),
                            "REVIEW",
                            OffsetDateTime.now(ZoneOffset.UTC),
                            List.of());
                });

        when(repository.markPublished(any(UUID.class), anyInt())).thenAnswer(invocation -> {
            published.countDown();
            return true;
        });

        OutboxDispatcher dispatcher = new OutboxDispatcher(
                repository,
                kafkaTemplate,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                s4Client,
                s4Service,
                25,
                12_000,
                concurrency);

        try {
            dispatcher.dispatchS4();

            // All permits are reserved before the first row is submitted, so
            // a second poll cannot claim more leased work while these are active.
            dispatcher.dispatchS4();

            assertTrue(started.await(3, TimeUnit.SECONDS),
                    "all S4 workers should start concurrently");
            assertEquals(concurrency, maximumActive.get(),
                    "S4 requests should run concurrently up to the configured bound");

            release.countDown();
            assertTrue(published.await(3, TimeUnit.SECONDS),
                    "all claimed S4 rows should be marked published after completion");

            // A poll while all permits were reserved must not claim another
            // batch. The workers release their permits in dispatchS4Message's
            // finally block after their completion path returns.
            verify(repository, times(1)).claimBatchForTopic(
                    concurrency, S4RiskAssessmentClient.OUTBOX_TOPIC);
            verify(repository, times(concurrency)).markPublished(any(UUID.class), anyInt());
        } finally {
            release.countDown();
            dispatcher.shutdownS4Workers();
        }
    }

    @Test
    void malformedS4PayloadStillRecordsTheDispatchStartForTimeoutObservation() throws Exception {
        OutboxRepository repository = mock(OutboxRepository.class);
        KafkaTemplate<String, MessageEnvelope> kafkaTemplate = mock(KafkaTemplate.class);
        S4RiskAssessmentClient s4Client = mock(S4RiskAssessmentClient.class);
        S4RiskAssessmentService s4Service = mock(S4RiskAssessmentService.class);
        OutboxMessage malformed = new OutboxMessage(
                UUID.randomUUID(), S4RiskAssessmentClient.OUTBOX_TOPIC,
                UUID.randomUUID().toString(), "{not-valid-json", 1);
        when(repository.claimBatchForTopic(1, S4RiskAssessmentClient.OUTBOX_TOPIC))
                .thenReturn(List.of(malformed), List.of());
        when(repository.markDispatchStarted(malformed.id(), 1)).thenReturn(true);
        CountDownLatch failed = new CountDownLatch(1);
        when(repository.markFailed(eq(malformed.id()), anyString(), eq(1))).thenAnswer(invocation -> {
            failed.countDown();
            return true;
        });

        OutboxDispatcher dispatcher = new OutboxDispatcher(
                repository, kafkaTemplate, new ObjectMapper().registerModule(new JavaTimeModule()),
                s4Client, s4Service, 25, 12_000, 1);
        try {
            dispatcher.dispatchS4();
            assertTrue(failed.await(3, TimeUnit.SECONDS),
                    "malformed S4 payload must mark the dispatch as failed");

            verify(repository).markDispatchStarted(malformed.id(), 1);
            verify(repository).markFailed(eq(malformed.id()), anyString(), eq(1));
            verifyNoInteractions(s4Client, s4Service, kafkaTemplate);
        } finally {
            dispatcher.shutdownS4Workers();
        }
    }

    @Test
    void kafkaPollExcludesS4RestRows() {
        OutboxRepository repository = mock(OutboxRepository.class);
        KafkaTemplate<String, MessageEnvelope> kafkaTemplate = mock(KafkaTemplate.class);
        S4RiskAssessmentClient s4Client = mock(S4RiskAssessmentClient.class);
        S4RiskAssessmentService s4Service = mock(S4RiskAssessmentService.class);
        when(repository.claimBatchExcludingTopic(
                25, S4RiskAssessmentClient.OUTBOX_TOPIC)).thenReturn(List.of());

        OutboxDispatcher dispatcher = new OutboxDispatcher(
                repository,
                kafkaTemplate,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                s4Client,
                s4Service,
                25,
                12_000,
                2);
        try {
            dispatcher.dispatch();
            verify(repository).claimBatchExcludingTopic(
                    25, S4RiskAssessmentClient.OUTBOX_TOPIC);
        } finally {
            dispatcher.shutdownS4Workers();
        }
    }

    private static OutboxMessage outboxMessage(UUID transactionId) throws Exception {
        String payload = """
                {
                  "transaction_id": "%s",
                  "transfer_type": "INTERNAL",
                  "source_account_id": "22222222-2222-4222-8222-222222222222",
                  "destination_account_id": "33333333-3333-4333-8333-333333333333",
                  "destination_iban": null,
                  "amount": 100000,
                  "currency": "IRR",
                  "occurred_at": "2026-12-20T20:00:00Z"
                }
                """.formatted(transactionId);
        return new OutboxMessage(
                UUID.randomUUID(),
                S4RiskAssessmentClient.OUTBOX_TOPIC,
                UUID.randomUUID().toString(),
                payload,
                1);
    }
}
