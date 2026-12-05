package edu.softwarelab.starter.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Contract tests for the proposed customer transfer-history API in Payment.yaml. */
class PaymentApiContractTest {
    private static JsonNode contract;

    @BeforeAll
    static void loadContract() throws Exception {
        Path path = Path.of("openapi", "Payment.yaml");
        assertTrue(Files.isRegularFile(path), "Payment OpenAPI contract is missing");
        try (InputStream input = Files.newInputStream(path)) {
            contract = new ObjectMapper(new YAMLFactory()).readTree(input);
        }
        assertEquals("3.1.0", contract.path("openapi").asText());
    }

    @Test
    void historyOperationDeclaresBearerAuthAndAllDocumentedFilters() {
        JsonNode operation = contract.at("/paths/~1transfers/get");
        assertFalse(operation.isMissingNode(), "GET /transfers is missing");
        assertEquals("listTransfers", operation.path("operationId").asText());
        assertTrue(operation.path("security").isArray());
        assertTrue(operation.path("security").get(0).has("bearerAuth"));
        assertEquals("http", contract.at("/components/securitySchemes/bearerAuth/type").asText());
        assertEquals("bearer", contract.at("/components/securitySchemes/bearerAuth/scheme").asText());
        assertEquals("JWT", contract.at("/components/securitySchemes/bearerAuth/bearerFormat").asText());

        Set<String> names = new HashSet<>();
        JsonNode parameters = operation.path("parameters");
        for (JsonNode reference : parameters) {
            JsonNode parameter = resolve(reference);
            names.add(parameter.path("name").asText());
        }
        assertEquals(Set.of("status", "from", "to", "limit", "cursor", "X-Correlation-ID"), names);

        JsonNode status = findParameter(operation, "status");
        assertEquals("query", status.path("in").asText());
        assertEquals("array", status.at("/schema/type").asText());
        assertEquals("#/components/schemas/TransferStatus",
                status.at("/schema/items/$ref").asText());
        assertEquals("form", status.path("style").asText());
        assertTrue(status.path("explode").asBoolean());

        JsonNode from = findParameter(operation, "from");
        JsonNode to = findParameter(operation, "to");
        assertEquals("date-time", from.at("/schema/format").asText());
        assertEquals("date-time", to.at("/schema/format").asText());
        assertTrue(from.path("description").asText().toLowerCase().contains("inclusive"));
        assertTrue(to.path("description").asText().toLowerCase().contains("exclusive"));
        assertTrue(from.at("/schema/pattern").asText().contains("[+-]"));
        assertTrue(to.at("/schema/pattern").asText().contains("[+-]"));

        JsonNode limit = findParameter(operation, "limit");
        assertEquals(1, limit.at("/schema/minimum").asInt());
        assertEquals(200, limit.at("/schema/maximum").asInt());
        assertEquals(50, limit.at("/schema/default").asInt());
        assertEquals("string", findParameter(operation, "cursor").at("/schema/type").asText());
    }

    @Test
    void historyResponseUsesNextCursorAndProblemDetailsForBadRequestAndUnauthorized() {
        JsonNode operation = contract.at("/paths/~1transfers/get");
        JsonNode responses = operation.path("responses");
        JsonNode success = responses.path("200").at("/content/application~1json/schema");
        assertEquals("#/components/schemas/TransferHistoryPage", success.path("$ref").asText());

        JsonNode history = contract.at("/components/schemas/TransferHistoryPage");
        assertEquals("array", history.at("/properties/data/type").asText());
        assertEquals("#/components/schemas/Transfer",
                history.at("/properties/data/items/$ref").asText());
        JsonNode cursor = history.path("properties").path("next_cursor").path("type");
        assertTrue(cursor.isArray());
        assertEquals("string", cursor.get(0).asText());
        assertEquals("null", cursor.get(1).asText());
        assertTrue(contains(history.path("required"), "data"));

        assertEquals("#/components/responses/ValidationError",
                responses.path("400").path("$ref").asText());
        assertEquals("#/components/responses/Unauthorized",
                responses.path("401").path("$ref").asText());
        JsonNode unauthorized = contract.at("/components/responses/Unauthorized");
        assertTrue(unauthorized.at("/content/application~1problem+json/schema/$ref").asText()
                .equals("#/components/schemas/Problem"));
        assertTrue(contract.at("/components/schemas/Problem/properties/errors/type").asText()
                .equals("array"));
        assertTrue(contains(contract.at("/components/schemas/Problem/required"), "code"));
        assertTrue(contains(contract.at("/components/schemas/TransferStatus/enum"), "COMPENSATING"));
    }

    private static JsonNode findParameter(JsonNode operation, String name) {
        for (JsonNode reference : operation.path("parameters")) {
            JsonNode parameter = resolve(reference);
            if (name.equals(parameter.path("name").asText())) {
                return parameter;
            }
        }
        fail("Missing parameter " + name);
        return null;
    }

    private static JsonNode resolve(JsonNode node) {
        JsonNode current = node;
        for (int depth = 0; current.has("$ref") && depth < 12; depth++) {
            String reference = current.path("$ref").asText();
            assertTrue(reference.startsWith("#/"), "Only local refs are supported: " + reference);
            current = contract.at(reference.substring(1));
            assertFalse(current.isMissingNode(), "Unresolved reference: " + reference);
        }
        return current;
    }

    private static boolean contains(JsonNode array, String expected) {
        if (!array.isArray()) return false;
        for (JsonNode value : array) {
            if (expected.equals(value.asText())) return true;
        }
        return false;
    }
}
