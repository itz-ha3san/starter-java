package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.*;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.messaging.S2ResultConsumer;
import edu.softwarelab.starter.service.*;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class SagaTransferE2ETest extends TestcontainersSupport {
    private static final String RESULT_TOPIC = S2ResultConsumer.TOPIC;
    private String schema;
    private DriverManagerDataSource adminDs;
    private DriverManagerDataSource ds;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ObjectMapper mapper;
    private TransferRepository transfers;
    private SagaStepRepository steps;
    private OutboxRepository outbox;
    private S2CommandPublisher s2;
    private S2ResultConsumer resultConsumer;

    @BeforeEach
    void setUp() throws Exception {
        schema = "s3e2e_" + UUID.randomUUID().toString().replace("-", "");
        adminDs = new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
        ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
        Properties p = new Properties();
        p.setProperty("currentSchema", schema);
        ds.setConnectionProperties(p);
        Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .createSchemas(true).locations("classpath:db/migration").load().migrate();

        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        mapper = new ObjectMapper().findAndRegisterModules();
        transfers = new TransferRepository(jdbc);
        steps = new SagaStepRepository(jdbc);
        outbox = new OutboxRepository(jdbc);
        s2 = new S2CommandPublisher(steps, outbox, mapper);
        SagaCommandService sagaCommands = new SagaCommandService(outbox, steps, mapper);
        resultConsumer = new S2ResultConsumer(new S2SettlementResultService(
                transfers, steps, sagaCommands, s2, mapper));

        ensureTopics(S2CommandPublisher.HOLD_TOPIC,
                S2CommandPublisher.INTERNAL_TRANSFER_TOPIC,
                S2CommandPublisher.RELEASE_TOPIC, RESULT_TOPIC);
    }

    @AfterEach
    void tearDown() {
        if (adminDs != null && schema != null) {
            new JdbcTemplate(adminDs).execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
    }

    @Test
    void internalTransferSettlesAfterBothS2ResultsAndDuplicateIsIgnored() throws Exception {
        Transfer t = saveTransfer();
        s2.publishHoldFunds(t);
        JsonNode hold = dispatchAndRead(S2CommandPublisher.HOLD_TOPIC);
        assertEquals("HoldFunds.v3", hold.path("message_type").asText());

        String holdResult = resultJson(hold, "HoldFundsResult.v3", "APPLIED",
                Map.of("status", "HELD"), null);
        consumePublishedResult(holdResult);
        assertEquals("EXECUTING", status(t.id()));

        JsonNode internal = dispatchAndRead(S2CommandPublisher.INTERNAL_TRANSFER_TOPIC);
        assertEquals("ExecuteInternalTransfer.v3", internal.path("message_type").asText());
        String applied = resultJson(internal, "ExecuteInternalTransferResult.v3", "APPLIED",
                Map.of("status", "INTERNAL_TRANSFERRED"), null);
        consumePublishedResult(applied);
        assertEquals("SETTLED", status(t.id()));

        consumePublishedResult(applied);
        assertEquals("SETTLED", status(t.id()));
        assertEquals(2, scalar("SELECT COUNT(*) FROM s2_result_inbox"));
        assertEquals(2, scalar("SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ?", t.id()));
    }

    @Test
    void rejectedHoldStopsSagaWithoutPublishingNextCommand() throws Exception {
        Transfer t = saveTransfer();
        s2.publishHoldFunds(t);
        JsonNode hold = dispatchAndRead(S2CommandPublisher.HOLD_TOPIC);
        String rejected = resultJson(hold, "HoldFundsResult.v3", "REJECTED", null,
                Map.of("code", "HOLD_REJECTED", "message", "test rejection"));
        consumePublishedResult(rejected);

        assertEquals("HOLD_FAILED", status(t.id()));
        assertEquals(1, scalar("SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ?", t.id()));
        assertEquals(0, scalar(
                "SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ? AND topic IN (?, ?)",
                t.id(), S2CommandPublisher.INTERNAL_TRANSFER_TOPIC, S2CommandPublisher.RELEASE_TOPIC));
    }

    @Test
    void rejectedInternalTransferIsCompensatedOnlyAfterReleaseConfirmation() throws Exception {
        Transfer t = saveTransfer();
        s2.publishHoldFunds(t);
        JsonNode hold = dispatchAndRead(S2CommandPublisher.HOLD_TOPIC);
        String held = resultJson(hold, "HoldFundsResult.v3", "APPLIED",
                Map.of("status", "HELD"), null);
        consumePublishedResult(held);

        JsonNode internal = dispatchAndRead(S2CommandPublisher.INTERNAL_TRANSFER_TOPIC);
        String rejected = resultJson(internal, "ExecuteInternalTransferResult.v3",
                "REJECTED", null, Map.of("code", "TRANSFER_REJECTED", "message", "test rejection"));
        consumePublishedResult(rejected);
        assertEquals("COMPENSATING", status(t.id()));

        JsonNode release = dispatchAndRead(S2CommandPublisher.RELEASE_TOPIC);
        assertEquals("ReleaseFunds.v3", release.path("message_type").asText());
        String released = resultJson(release, "ReleaseFundsResult.v3", "APPLIED",
                Map.of("status", "RELEASED"), null);
        consumePublishedResult(released);

        assertEquals("FAILED", status(t.id()));
        assertEquals(3, scalar("SELECT COUNT(*) FROM s2_result_inbox"));
    }

    @Test
    void commandIdentityAndPayloadSurvivePublisherReconstruction() {
        Transfer t = saveTransfer();
        s2.publishHoldFunds(t);
        String payload1 = jdbc.queryForObject(
                "SELECT command_payload::text FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                String.class, t.id());
        UUID operation1 = jdbc.queryForObject(
                "SELECT operation_id FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                UUID.class, t.id());

        new S2CommandPublisher(steps, outbox, mapper).publishHoldFunds(t);

        String payload2 = jdbc.queryForObject(
                "SELECT command_payload::text FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                String.class, t.id());
        UUID operation2 = jdbc.queryForObject(
                "SELECT operation_id FROM saga_steps WHERE transfer_id = ? AND step = 's2-hold'",
                UUID.class, t.id());
        assertEquals(payload1, payload2);
        assertEquals(operation1, operation2);
        assertEquals(1, scalar(
                "SELECT COUNT(*) FROM outbox_messages WHERE aggregate_id = ? AND topic = ?",
                t.id(), S2CommandPublisher.HOLD_TOPIC));
    }

    private Transfer saveTransfer() {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Transfer t = new Transfer(id, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 250000L, "IRR",
                TransferStatus.HOLDING, true, "KAN-102 internal E2E",
                "kan102-e2e-" + id, UUID.randomUUID(), sha256("KAN-102 " + id),
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
        transfers.save(t);
        return t;
    }

    private JsonNode dispatchAndRead(String topic) throws Exception {
        KafkaConsumer<String, String> consumer = consumer(topic, "latest");
        try {
            List<OutboxMessage> batch = outbox.claimBatch(20);
            assertFalse(batch.isEmpty(), "expected outbox command for " + topic);
            OutboxMessage expected = null;
            for (OutboxMessage item : batch) {
                try (KafkaProducer<String, String> producer = producer()) {
                    producer.send(new ProducerRecord<>(item.topic(), item.messageKey(), item.payload()))
                            .get(10, TimeUnit.SECONDS);
                }
                outbox.markPublished(item.id());
                if (topic.equals(item.topic())) expected = item;
            }
            assertNotNull(expected);
            long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < until) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(200))) {
                    if (topic.equals(r.topic())) return mapper.readTree(r.value());
                }
            }
            throw new AssertionError("Timed out waiting for " + topic);
        } finally {
            consumer.close();
        }
    }

    /**
     * Subscribe and establish the consumer assignment BEFORE publishing. This
     * removes the publish/subscribe race and lets us use "latest" offsets.
     * Match the semantic message identifiers, not the serialized JSON text.
     */
    private void consumePublishedResult(String json) throws Exception {
        MessageEnvelope expected = mapper.readValue(json, MessageEnvelope.class);
        KafkaConsumer<String, String> c = consumer(RESULT_TOPIC, "latest");
        try {
            publishResult(json);
            long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < until) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(200))) {
                    MessageEnvelope actual = mapper.readValue(r.value(), MessageEnvelope.class);
                    if (Objects.equals(expected.getMessageId(), actual.getMessageId())
                            && Objects.equals(expected.getCausationId(), actual.getCausationId())
                            && Objects.equals(expected.getOperationId(), actual.getOperationId())) {
                        tx.executeWithoutResult(s -> resultConsumer.onResult(actual, null));
                        return;
                    }
                }
            }
            throw new AssertionError("Timed out waiting for S2 result messageId="
                    + expected.getMessageId() + ", causationId=" + expected.getCausationId());
        } finally {
            c.close();
        }
    }

    private void publishResult(String json) throws Exception {
        try (KafkaProducer<String, String> p = producer()) {
            p.send(new ProducerRecord<>(RESULT_TOPIC, null, json)).get(10, TimeUnit.SECONDS);
        }
    }


    private KafkaConsumer<String, String> consumer(String topic, String offsetReset) {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaBootstrapServers());
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "kan102-e2e-" + UUID.randomUUID());
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, offsetReset);
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");

        KafkaConsumer<String, String> c = new KafkaConsumer<>(p);
        c.subscribe(List.of(topic));

        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (c.assignment().isEmpty() && System.nanoTime() < until)
            c.poll(Duration.ofMillis(100));

        Set<TopicPartition> assigned = c.assignment();
        assertFalse(assigned.isEmpty(), "No Kafka partition assignment for " + topic);

        // Force Kafka to resolve the initial position before any message is published.
        for (TopicPartition partition : assigned)
            c.position(partition);

        return c;
    }


    private KafkaProducer<String, String> producer() {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaBootstrapServers());
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        return new KafkaProducer<>(p);
    }

    private String resultJson(JsonNode command, String resultType, String outcome,
                              Map<String, Object> data, Map<String, Object> error) throws Exception {
        MessageEnvelope envelope = MessageEnvelope.builder()
                .messageId(UUID.randomUUID()).schemaVersion("3.0")
                .transactionId(UUID.fromString(command.path("transaction_id").asText()))
                .correlationId(UUID.fromString(command.path("correlation_id").asText()))
                .causationId(UUID.fromString(command.path("message_id").asText()))
                .occurredAt(OffsetDateTime.now(ZoneOffset.UTC)).producer("S2-LDG")
                .messageType(resultType)
                .operationId(UUID.fromString(command.path("operation_id").asText()))
                .outcome(outcome).data(data)
                .error(error == null ? null : operationError(error,
                        UUID.fromString(command.path("correlation_id").asText())))
                .build();
        return mapper.writeValueAsString(envelope);
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, id);
    }

    private int scalar(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private void ensureTopics(String... names) throws Exception {
        try (AdminClient admin = AdminClient.create(Map.of("bootstrap.servers", kafkaBootstrapServers()))) {
            Set<String> existing = admin.listTopics().names().get(10, TimeUnit.SECONDS);
            List<NewTopic> missing = Arrays.stream(names).filter(n -> !existing.contains(n))
                    .map(n -> new NewTopic(n, 1, (short) 1)).toList();
            if (!missing.isEmpty()) admin.createTopics(missing).all().get(10, TimeUnit.SECONDS);
        }
    }

    /** Build the closed S2 v3 OperationError shape required for a definitive rejection. */
    private static Map<String, Object> operationError(Map<String, Object> source, UUID correlationId) {
        Object rawCode = source.get("code");
        if (!(rawCode instanceof String code) || code.isBlank()) {
            throw new IllegalArgumentException("S2 rejection fixture requires a non-blank error code");
        }
        String detail = "S2 definitively rejected the requested ledger operation";
        return Map.of(
                "code", code,
                "retryable", false,
                "public_message", "The ledger operation was rejected",
                "problem", Map.of(
                        "type", "https://errors.labbank.example/ledger-operation-rejected",
                        "title", "Ledger operation rejected",
                        "status", 422,
                        "code", code,
                        "detail", detail,
                        "correlation_id", correlationId.toString()));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
