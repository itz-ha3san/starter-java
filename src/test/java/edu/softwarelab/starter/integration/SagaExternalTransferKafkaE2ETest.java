package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.*;
import edu.softwarelab.starter.messaging.*;
import edu.softwarelab.starter.service.*;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Testcontainers
class SagaExternalTransferKafkaE2ETest extends TestcontainersSupport {
    private String schema;
    private DriverManagerDataSource adminDataSource;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private ObjectMapper mapper;

    private TransferRepository transfers;
    private OutboxRepository outbox;
    private SagaStepRepository steps;
    private S5InquiryRepository inquiries;

    private SagaCommandService commands;
    private S2CommandPublisher s2Commands;
    private S5InquiryCommandService inquiryCommands;

    private S2ResultConsumer s2Consumer;
    private S5ResultConsumer s5Consumer;

    @BeforeEach
    void setUp() throws Exception {
        schema = "s3s5kafka_" + UUID.randomUUID().toString().replace("-", "");
        adminDataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());

        Properties properties = new Properties();
        properties.setProperty("currentSchema", schema);
        dataSource.setConnectionProperties(properties);

        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).createSchemas(true)
                .locations("classpath:db/migration").load().migrate();

        jdbc = new JdbcTemplate(dataSource);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        mapper = new ObjectMapper().findAndRegisterModules();

        transfers = new TransferRepository(jdbc);
        outbox = new OutboxRepository(jdbc);
        steps = new SagaStepRepository(jdbc);
        inquiries = new S5InquiryRepository(jdbc);

        commands = new SagaCommandService(outbox, steps, mapper);
        s2Commands = new S2CommandPublisher(steps, outbox, mapper);
        inquiryCommands = new S5InquiryCommandService(inquiries, outbox, mapper);

        S2SettlementResultService s2Results = new S2SettlementResultService(transfers, steps, commands, s2Commands, mapper);
        S5SettlementResultService s5SettlementResults = new S5SettlementResultService(transfers, commands, mapper);
        S5InquiryResultService s5InquiryResults = new S5InquiryResultService(transfers, inquiries, commands, mapper);

        s2Consumer = new S2ResultConsumer(s2Results);
        s5Consumer = new S5ResultConsumer(s5SettlementResults, s5InquiryResults);

        ensureTopics(S5ExternalTransferProducer.TOPIC, S5ResultConsumer.TOPIC, S5InquiryCommandService.TOPIC,
                S2CommandPublisher.CAPTURE_TOPIC, S2CommandPublisher.RELEASE_TOPIC, S2ResultConsumer.TOPIC);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schema != null)
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
    }

    @Test
    void settledExternalTransferFlowsThroughKafkaAndDuplicateResultIsIgnored() throws Exception {
        Transfer transfer = createExternalTransfer(TransferStatus.FUNDS_RESERVED);

        transactions.executeWithoutResult(status -> {
            transfers.save(transfer);
            commands.enqueueExternalTransfer(transfer);
        });

        // Dispatch the persisted S5 command through Kafka.
        MessageEnvelope s5Command = dispatchCommand(transfer.id(), S5ExternalTransferProducer.TOPIC);
        assertEquals("ExecuteExternalTransfer.v3", s5Command.getMessageType());

        // S5 reports SETTLED through its actual result topic.
        MessageEnvelope settled = s5ExecutionResult(s5Command, transfer);
        consumeS5Result(settled);

        assertEquals("CLEARING", status(transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));

        // Redelivery of the same event must not create another Capture.
        consumeS5Result(settled);
        assertEquals("CLEARING", status(transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));

        // Dispatch CaptureFunds and obtain its actual persisted identity.
        MessageEnvelope captureCommand = dispatchCommand(transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC);
        assertEquals("CaptureFunds.v3", captureCommand.getMessageType());

        MessageEnvelope captured = s2Result(captureCommand, "CaptureFundsResult.v3", Map.of("status", "CAPTURED"));
        consumeS2Result(captured);

        assertEquals("SETTLED", status(transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ?
                   AND event_type = 'FUNDS_CAPTURED'
                """, transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ?
                   AND event_type = 'TRANSFER_SETTLED'
                """, transfer.id()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "PENDING"})
    void ambiguousCaptureResultKeepsTransferNonTerminalAndDoesNotReleaseFunds(String outcome) throws Exception {
        Transfer transfer = createExternalTransfer(TransferStatus.FUNDS_RESERVED);

        transactions.executeWithoutResult(status -> {
            transfers.save(transfer);
            commands.enqueueExternalTransfer(transfer);
        });

        MessageEnvelope s5Command = dispatchCommand(transfer.id(), S5ExternalTransferProducer.TOPIC);
        MessageEnvelope settled = s5ExecutionResult(s5Command, transfer);
        consumeS5Result(settled);

        assertEquals("CLEARING", status(transfer.id()));

        MessageEnvelope captureCommand = dispatchCommand(transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC);
        assertEquals("CaptureFunds.v3", captureCommand.getMessageType());

        MessageEnvelope ambiguousResult = s2AmbiguousResult(captureCommand, "CaptureFundsResult.v3", outcome);
        consumeS2Result(ambiguousResult);

        assertEquals("CLEARING", status(transfer.id()));

        assertEquals(1, count("""
            SELECT COUNT(*) FROM outbox_messages
             WHERE aggregate_id = ? AND topic = ?
            """, transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));

        assertEquals(0, count("""
            SELECT COUNT(*) FROM outbox_messages
             WHERE aggregate_id = ? AND topic = ?
            """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals(0, count("""
            SELECT COUNT(*) FROM transfer_events
             WHERE transfer_id = ?
               AND event_type = 'TRANSFER_SETTLED'
            """, transfer.id()));

        assertEquals(1, count("""
            SELECT COUNT(*) FROM transfer_events
             WHERE transfer_id = ?
               AND event_type = 'S2_RESULT_UNKNOWN'
            """, transfer.id()));
    }

    @Test
    void failedInquiryFlowsThroughKafkaAndTransferFailsOnlyAfterRelease() throws Exception {
        Transfer transfer = createExternalTransfer(TransferStatus.CLEARING);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        transactions.executeWithoutResult(status -> {
            transfers.save(transfer);
            commands.enqueueExternalTransfer(transfer);
            inquiries.startTracking(transfer.id(), now);
            inquiryCommands.enqueue(transfer, 1, now.plusSeconds(60));
        });

        // Dispatch the persisted Inquiry command through Kafka.
        MessageEnvelope inquiryCommand = dispatchCommand(transfer.id(), S5InquiryCommandService.TOPIC);
        assertEquals("InquireExternalTransfer.v3", inquiryCommand.getMessageType());

        // Only an authoritative FAILED inquiry starts compensation.
        MessageEnvelope failedInquiry = s5InquiryResult(inquiryCommand, transfer, "FAILED");
        consumeS5Result(failedInquiry);

        assertEquals("COMPENSATING", status(transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        // Duplicate inquiry delivery must not enqueue another Release.
        consumeS5Result(failedInquiry);
        assertEquals(1, count("""
                SELECT COUNT(*) FROM outbox_messages
                 WHERE aggregate_id = ? AND topic = ?
                """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        // S2 must confirm RELEASED before S3 marks the transfer FAILED.
        MessageEnvelope releaseCommand = dispatchCommand(transfer.id(), SagaCommandService.S2_RELEASE_TOPIC);
        assertEquals("ReleaseFunds.v3", releaseCommand.getMessageType());

        MessageEnvelope released = s2Result(releaseCommand, "ReleaseFundsResult.v3", Map.of("status", "RELEASED"));
        consumeS2Result(released);

        assertEquals("FAILED", status(transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ?
                   AND event_type = 'FUNDS_RELEASED'
                """, transfer.id()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM transfer_events
                 WHERE transfer_id = ?
                   AND event_type = 'TRANSFER_FAILED'
                """, transfer.id()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "PENDING"})
    void ambiguousReleaseResultKeepsTransferCompensatingAndDoesNotFailIt(String outcome) throws Exception {
        Transfer transfer = createExternalTransfer(TransferStatus.CLEARING);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        transactions.executeWithoutResult(status -> {
            transfers.save(transfer);
            commands.enqueueExternalTransfer(transfer);
            inquiries.startTracking(transfer.id(), now);
            inquiryCommands.enqueue(transfer, 1, now.plusSeconds(60));
        });

        MessageEnvelope inquiryCommand = dispatchCommand(transfer.id(), S5InquiryCommandService.TOPIC);
        MessageEnvelope failedInquiry =
                s5InquiryResult(inquiryCommand, transfer, "FAILED");
        consumeS5Result(failedInquiry);

        assertEquals("COMPENSATING", status(transfer.id()));

        MessageEnvelope releaseCommand = dispatchCommand(transfer.id(), SagaCommandService.S2_RELEASE_TOPIC);
        assertEquals("ReleaseFunds.v3", releaseCommand.getMessageType());

        MessageEnvelope ambiguousResult = s2AmbiguousResult(releaseCommand, "ReleaseFundsResult.v3", outcome);
        consumeS2Result(ambiguousResult);

        assertEquals("COMPENSATING", status(transfer.id()));

        assertEquals(1, count("""
            SELECT COUNT(*) FROM outbox_messages
             WHERE aggregate_id = ? AND topic = ?
            """, transfer.id(), SagaCommandService.S2_RELEASE_TOPIC));

        assertEquals(0, count("""
            SELECT COUNT(*) FROM outbox_messages
             WHERE aggregate_id = ? AND topic = ?
            """, transfer.id(), SagaCommandService.S2_CAPTURE_TOPIC));

        assertEquals(0, count("""
            SELECT COUNT(*) FROM transfer_events
             WHERE transfer_id = ?
               AND event_type = 'TRANSFER_FAILED'
            """, transfer.id()));

        assertEquals(0, count("""
            SELECT COUNT(*) FROM transfer_events
             WHERE transfer_id = ?
               AND event_type = 'FUNDS_RELEASED'
            """, transfer.id()));

        assertEquals(1, count("""
            SELECT COUNT(*) FROM transfer_events
             WHERE transfer_id = ?
               AND event_type = 'S2_RESULT_UNKNOWN'
            """, transfer.id()));
    }

    private MessageEnvelope dispatchCommand(UUID transferId, String topic) throws Exception {
        String payload = jdbc.queryForObject("""
                SELECT payload::text
                  FROM outbox_messages
                 WHERE aggregate_id = ?
                   AND topic = ?
                """, String.class, transferId, topic);
        return mapper.readValue(sendAndRead(topic, payload), MessageEnvelope.class);
    }

    private void consumeS5Result(MessageEnvelope envelope) throws Exception {
        String received = sendAndRead(S5ResultConsumer.TOPIC, mapper.writeValueAsString(envelope));
        MessageEnvelope actual = mapper.readValue(received, MessageEnvelope.class);
        transactions.executeWithoutResult(status -> s5Consumer.onExternalTransferResult(actual, null));
    }

    private void consumeS2Result(MessageEnvelope envelope) throws Exception {
        String received = sendAndRead(S2ResultConsumer.TOPIC, mapper.writeValueAsString(envelope));
        MessageEnvelope actual = mapper.readValue(received, MessageEnvelope.class);
        transactions.executeWithoutResult(status -> s2Consumer.onResult(actual, null));
    }

    private String sendAndRead(String topic, String payload) throws Exception {
        Properties consumerProperties = new Properties();
        consumerProperties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaBootstrapServers());
        consumerProperties.put(ConsumerConfig.GROUP_ID_CONFIG, "kan38-" + UUID.randomUUID());
        consumerProperties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        consumerProperties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        consumerProperties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        consumerProperties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProperties)) {
            consumer.subscribe(List.of(topic));
            long assignmentDeadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();

            while (consumer.assignment().isEmpty() && System.nanoTime() < assignmentDeadline) {
                consumer.poll(Duration.ofMillis(100));
            }

            Set<TopicPartition> assignment = consumer.assignment();
            assertFalse(assignment.isEmpty(), "Kafka consumer was not assigned to " + topic);
            for (TopicPartition partition : assignment) consumer.position(partition);

            Properties producerProperties = new Properties();
            producerProperties.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaBootstrapServers());
            producerProperties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            producerProperties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            producerProperties.put(ProducerConfig.ACKS_CONFIG, "all");

            String key = mapper.readTree(payload).path("transaction_id").asText();

            try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProperties)) {
                producer.send(new ProducerRecord<>(topic, key, payload)).get(10, TimeUnit.SECONDS);
            }

            long messageDeadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < messageDeadline)
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200)))
                    if (topic.equals(record.topic()))
                        return record.value();

            throw new AssertionError("Timed out waiting for Kafka message on " + topic);
        }
    }

    private MessageEnvelope s5ExecutionResult(MessageEnvelope command, Transfer transfer) {
        return MessageEnvelope.builder()
                .messageId(UUID.randomUUID()).schemaVersion("3.0")
                .transactionId(transfer.id()).correlationId(transfer.correlationId())
                .causationId(command.getMessageId()).occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S5-STL").messageType("ExecuteExternalTransferResult.v3")
                .operationId(command.getOperationId()).outcome("APPLIED")
                .data(Map.of(
                        "dest_iban", transfer.destIban(),
                        "amount", transfer.amount(),
                        "currency", transfer.currency(),
                        "external_reference", "KAN38-" + transfer.id(),
                        "status", "SETTLED",
                        "updated_at", OffsetDateTime.now(ZoneOffset.UTC).toString()))
                .build();
    }

    private MessageEnvelope s5InquiryResult(MessageEnvelope command, Transfer transfer, String snapshotStatus) {
        return MessageEnvelope.builder()
                .messageId(UUID.randomUUID()).schemaVersion("3.0")
                .transactionId(transfer.id()).correlationId(transfer.correlationId())
                .causationId(command.getMessageId()).occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S5-STL").messageType("InquireExternalTransferResult.v3")
                .operationId(command.getOperationId()).outcome("APPLIED")
                .data(Map.of(
                        "dest_iban", transfer.destIban(),
                        "amount", transfer.amount(),
                        "currency", transfer.currency(),
                        "external_reference", "KAN38-INQ-" + transfer.id(),
                        "status", snapshotStatus,
                        "updated_at", OffsetDateTime.now(ZoneOffset.UTC).toString()))
                .build();
    }

    private MessageEnvelope s2Result(MessageEnvelope command, String messageType, Map<String, Object> data) {
        return MessageEnvelope.builder()
                .messageId(UUID.randomUUID()).schemaVersion("3.0")
                .transactionId(command.getTransactionId()).correlationId(command.getCorrelationId())
                .causationId(command.getMessageId()).occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S2-LDG").messageType(messageType)
                .operationId(command.getOperationId()).outcome("APPLIED").data(data)
                .build();
    }

    private MessageEnvelope s2AmbiguousResult(MessageEnvelope command, String messageType, String outcome) {
        MessageEnvelope.Builder builder = MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion("3.0")
                .transactionId(command.getTransactionId())
                .correlationId(command.getCorrelationId())
                .causationId(command.getMessageId())
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC))
                .producer("S2-LDG")
                .messageType(messageType)
                .operationId(command.getOperationId())
                .outcome(outcome);

        if ("UNKNOWN".equals(outcome)) {
            builder.error(Map.of(
                    "code", "TEMPORARY_UNAVAILABLE",
                    "retryable", true,
                    "public_message", "S2 could not determine the operation result"));
        }

        return builder.build();
    }

    private Transfer createExternalTransfer(TransferStatus initialStatus) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        return new Transfer(
                id, "001200456789", null, "IR123456789012345678901234", UUID.randomUUID(), null,
                2_500_000L, "IRR", initialStatus, false, "KAN-38 Kafka external transfer",
                "kan38-kafka-" + id, UUID.randomUUID(), "c".repeat(64), "APPROVED", 10, null,
                now, now, 0L, UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }

    private String status(UUID transferId) {
        return jdbc.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, transferId);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private void ensureTopics(String... names) throws Exception {
        try (AdminClient admin = AdminClient.create(Map.of("bootstrap.servers", kafkaBootstrapServers()))) {
            Set<String> existing = admin.listTopics().names().get(10, TimeUnit.SECONDS);
            List<NewTopic> missing = Arrays.stream(names)
                    .filter(name -> !existing.contains(name))
                    .map(name -> new NewTopic(name, 1, (short) 1))
                    .toList();

            if (!missing.isEmpty())
                admin.createTopics(missing).all().get(10, TimeUnit.SECONDS);
        }
    }
}
