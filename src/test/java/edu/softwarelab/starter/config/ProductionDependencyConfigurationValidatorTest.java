package edu.softwarelab.starter.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ProductionDependencyConfigurationValidatorTest {
    private static final String S1_HTTPS = "https://s1.lab.local";
    private static final String S1_JWKS_HTTPS = "https://s1.lab.local/.well-known/jwks.json";
    private static final String S2_REST_HTTPS = "https://ledger.lab.local";
    private static final String S4_HTTPS = "https://risk.lab.local";
    private static final String CALLBACK_JWKS_HTTPS =
            "https://risk.lab.local/.well-known/jwks-s3-callback.json";
    private static final String S5_TOKEN = "s5-webhook-service-token-for-tests-012345";
    private static final String NEIGHBOR_TOKEN = "neighbor-status-service-token-tests-123456";
    private static final String S2_TOKEN = "s2-rest-service-token-for-tests-012345678";
    private static final String S2_CLEARING_ACCOUNT_ID =
            "11111111-2222-4333-8444-555555555555";

    private static void validate(
            String s1, boolean s1Http, String s1Jwks, boolean ownerAuth,
            String transport, String kafka, String s2, String s2Token,
            String s4, boolean s4Http, String s4User, String s4Password, String callbackJwks,
            String s5Token, String neighborToken) {
        ProductionDependencyConfigurationValidator.validate(
                s1, s1Http, s1Jwks, ownerAuth, transport, kafka, s2, s2Token,
                S2_CLEARING_ACCOUNT_ID, s4, s4Http, s4User, s4Password,
                callbackJwks, true, s5Token, neighborToken);
    }

    @Test
    void acceptsCompleteProductionConfigurationWithKafkaSagaTransport() {
        assertDoesNotThrow(() -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
    }

    @Test
    void acceptsRestSagaTransportOnlyWithHttpsAndItsServiceToken() {
        assertDoesNotThrow(() -> validate(S1_HTTPS, false, "", false,
                "REST", "", S2_REST_HTTPS, S2_TOKEN,
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
    }

    @Test
    void requiresCoreS1AndS4DependenciesAndCallbackKeys() {
        assertThrows(IllegalStateException.class, () -> validate("", false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                "", false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                "", S5_TOKEN, NEIGHBOR_TOKEN));
    }

    @Test
    void rejectsIncompleteS4CallbackJwtVerifierEvenWhenTheJwksUrlIsValid() {
        assertThrows(IllegalStateException.class, () -> ProductionDependencyConfigurationValidator.validate(
                S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, false, S5_TOKEN, NEIGHBOR_TOKEN));
    }

    @Test
    void requiresOwnerJwksOnlyWhenTheOwnerJwtFeatureIsEnabled() {
        assertDoesNotThrow(() -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> validate(S1_HTTPS, false, "", true,
                        "KAFKA", "kafka.internal:9092", "", "",
                        S4_HTTPS, false, "s3-payment", "strong-s4-password",
                        CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertTrue(error.getMessage().contains("S1_OWNER_JWKS_URI"));
    }

    @Test
    void productionKafkaBootstrapMustNotResolveToTheApplicationContainerItself() {
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "localhost:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "127.0.0.1:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertDoesNotThrow(() -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka-1.internal:9092,kafka-2.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertDoesNotThrow(() -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "[2001:db8::10]:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
    }

    @Test
    void productionKafkaBootstrapRejectsInvalidPortsAndWildcardIpv6() {
        for (String endpoint : java.util.List.of(
                "kafka.internal:",
                "kafka.internal:abc",
                "kafka.internal:0",
                "kafka.internal:65536",
                "[::]:9092")) {
            assertThrows(IllegalStateException.class,
                    () -> validate(S1_HTTPS, false, "", false,
                            "KAFKA", endpoint, "", "",
                            S4_HTTPS, false, "s3-payment", "strong-s4-password",
                            CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN),
                    "must reject unsafe Kafka endpoint: " + endpoint);
        }
    }

    @Test
    void productionRestTransportRequiresExplicitProviderV3ContractAcceptance() {
        assertDoesNotThrow(() -> ProductionDependencyConfigurationValidator.requireRestContractAccepted(true));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.requireRestContractAccepted(false));
        assertTrue(error.getMessage().contains("S2 v3 REST contract"));
    }

    @Test
    void restHoldMustOutliveTheMaximumS5InquiryWindowWithRecoveryBuffer() {
        assertDoesNotThrow(() -> ProductionDependencyConfigurationValidator.requireRestHoldTtl(10_800));
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.requireRestHoldTtl(7_200));
        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.requireRestHoldTtl(900));
    }

    @Test
    void requiresTheSelectedS2TransportConfiguration() {
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "REST", "", "", S2_TOKEN,
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "REST", "", S2_REST_HTTPS, "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "AMQP", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
    }

    @Test
    void restSagaRequiresTheAuthoritativeClearingAccountUuid() {
        IllegalStateException missing = assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, "", false,
                        "REST", "", S2_REST_HTTPS, S2_TOKEN, "",
                        S4_HTTPS, false, "s3-payment", "strong-s4-password",
                        CALLBACK_JWKS_HTTPS, true, S5_TOKEN, NEIGHBOR_TOKEN));
        assertTrue(missing.getMessage().contains("S2_REST_CLEARING_ACCOUNT_ID"));

        assertThrows(IllegalStateException.class,
                () -> ProductionDependencyConfigurationValidator.validate(
                        S1_HTTPS, false, "", false,
                        "REST", "", S2_REST_HTTPS, S2_TOKEN, "not-a-uuid",
                        S4_HTTPS, false, "s3-payment", "strong-s4-password",
                        CALLBACK_JWKS_HTTPS, true, S5_TOKEN, NEIGHBOR_TOKEN));

        assertDoesNotThrow(() -> ProductionDependencyConfigurationValidator.validate(
                S1_HTTPS, false, "", false,
                "REST", "", S2_REST_HTTPS, S2_TOKEN, S2_CLEARING_ACCOUNT_ID,
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, true, S5_TOKEN, NEIGHBOR_TOKEN));
    }

    @Test
    void rejectsMissingOrWeakInternalEndpointSecrets() {
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, "", NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, "short"));
    }

    @Test
    void rejectsReusingOneSecretAcrossInternalEndpoints() {
        assertThrows(IllegalStateException.class, () -> validate(S1_HTTPS, false, "", false,
                "KAFKA", "kafka.internal:9092", "", "",
                S4_HTTPS, false, "s3-payment", "strong-s4-password",
                CALLBACK_JWKS_HTTPS, S5_TOKEN, S5_TOKEN));
    }

    @Test
    void rejectsLoopbackAndPrivateHttpsProviderHostsInProduction() {
        String[] localHttpsUrls = {
                "https://localhost:8443",
                "https://127.0.0.1:8443",
                "https://host.docker.internal:8443",
                "https://10.0.1.5",
                "https://192.168.1.10",
                "https://172.20.0.4"
        };
        for (String url : localHttpsUrls) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> validate(url, false, "", false,
                            "KAFKA", "kafka.internal:9092", "", "",
                            S4_HTTPS, false, "s3-payment", "strong-s4-password",
                            CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
            assertTrue(error.getMessage().contains("S1_BASE_URL"), url);
        }
        IllegalStateException jwks = assertThrows(IllegalStateException.class,
                () -> validate(S1_HTTPS, false, "", false,
                        "KAFKA", "kafka.internal:9092", "", "",
                        S4_HTTPS, false, "s3-payment", "strong-s4-password",
                        "https://127.0.0.1/.well-known/jwks-s3-callback.json",
                        S5_TOKEN, NEIGHBOR_TOKEN));
        assertTrue(jwks.getMessage().contains("S4_CALLBACK_JWKS_URI"));
    }

    @Test
    void rejectsHttpProviderEndpointsAndDevelopmentOverrides() {
        IllegalStateException s1 = assertThrows(IllegalStateException.class,
                () -> validate("http://account:8081", false, "", false,
                        "KAFKA", "kafka.internal:9092", "", "",
                        S4_HTTPS, false, "s3-payment", "strong-s4-password",
                        CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertTrue(s1.getMessage().contains("S1_BASE_URL"));

        IllegalStateException s2 = assertThrows(IllegalStateException.class,
                () -> validate(S1_HTTPS, false, "", false,
                        "REST", "", "http://ledger:8082", S2_TOKEN,
                        S4_HTTPS, false, "s3-payment", "strong-s4-password",
                        CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertTrue(s2.getMessage().contains("S2_REST_BASE_URL"));

        assertThrows(IllegalStateException.class,
                () -> validate(S1_HTTPS, true, "", false,
                        "KAFKA", "kafka.internal:9092", "", "",
                        S4_HTTPS, false, "s3-payment", "strong-s4-password",
                        CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
        assertThrows(IllegalStateException.class,
                () -> validate(S1_HTTPS, false, "", false,
                        "KAFKA", "kafka.internal:9092", "", "",
                        S4_HTTPS, true, "s3-payment", "strong-s4-password",
                        CALLBACK_JWKS_HTTPS, S5_TOKEN, NEIGHBOR_TOKEN));
    }
}
