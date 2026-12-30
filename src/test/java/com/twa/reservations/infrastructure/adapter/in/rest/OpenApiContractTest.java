package com.twa.reservations.infrastructure.adapter.in.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.CancelReservationUseCase;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.application.port.in.GetReservationUseCase;
import com.twa.reservations.application.port.in.ListReservationsUseCase;
import com.twa.reservations.application.port.in.ModifyReservationUseCase;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.infrastructure.adapter.in.rest.mapper.ReservationRestMapper;
import com.twa.reservations.infrastructure.config.OpenApiConfiguration;
import com.twa.reservations.infrastructure.security.SecurityConfiguration;
import com.twa.reservations.support.WebSliceConfiguration;
import com.twa.reservations.support.WithMockActor;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.condition.PathPatternsRequestCondition;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Verifies that the document springdoc generates really describes this API.
 *
 * <p>Generating the documentation solves the problem of the file going stale,
 * but introduces another one: what is generated is only as good as the
 * annotations. An endpoint without {@code @Operation} still shows up (empty),
 * and a status code that the {@code @RestControllerAdvice} produces but nobody
 * declared does not show up anywhere. None of that breaks the build on its
 * own.
 *
 * <p>These tests cover that gap. They compare the document against three
 * sources independent of the annotations:
 *
 * <ol>
 *   <li>the routes Spring has registered, in both directions;</li>
 *   <li>the status codes the adapter can really return, which are the ones
 *       {@code ReservationControllerTest} exercises;</li>
 *   <li>the body of a real error response, property by property.</li>
 * </ol>
 */
@WebMvcTest(
        properties = {
            "reservations.security.rate-limit.enabled=false",
            // Off by default in application.yml; it is turned on here to be
            // able to read the document this test verifies.
            "springdoc.api-docs.enabled=true"
        })
@Import({
    ReservationRestMapper.class,
    OpenApiConfiguration.class,
    SecurityConfiguration.class,
    WebSliceConfiguration.class
})
@ImportAutoConfiguration({
    SpringDocConfiguration.class,
    SpringDocConfigProperties.class,
    SpringDocWebMvcConfiguration.class
})
// The document is served without a token (see SecurityConfiguration#API_DOCS);
// the actor is needed for the only test that exercises a real endpoint, the one
// that compares the error schema against a real 404.
@WithMockActor
@DisplayName("Generated OpenAPI contract")
class OpenApiContractTest {

    private static final String API_DOCS = "/v3/api-docs";

    private static final String RESERVATIONS = "/v1/reservations";
    private static final String RESERVATION = "/v1/reservations/{reservationId}";

    /**
     * Codes each operation can return.
     *
     * <p>They are not deduced from the document (that would be circular): they
     * are the ones {@code ReservationControllerTest} exercises against the real
     * controller.
     */
    private static final Map<String, Set<String>> EXPECTED_STATUS_CODES = Map.of(
            "post " + RESERVATIONS, Set.of("200", "201", "400", "401", "409", "429"),
            "get " + RESERVATIONS, Set.of("200", "400", "401", "403", "429"),
            "get " + RESERVATION, Set.of("200", "304", "400", "401", "404", "429"),
            "put " + RESERVATION, Set.of("200", "400", "401", "404", "409", "429"),
            "delete " + RESERVATION, Set.of("200", "400", "401", "404", "409", "429"));

    private static JsonNode document;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RequestMappingHandlerMapping handlerMapping;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private CreateReservationUseCase createReservation;

    @MockitoBean
    private GetReservationUseCase getReservation;

    @MockitoBean
    private ListReservationsUseCase listReservations;

    @MockitoBean
    private ModifyReservationUseCase modifyReservation;

    @MockitoBean
    private CancelReservationUseCase cancelReservation;

    /**
     * The version cache is a dependency of the controller. A mock is enough
     * here: what is verified is the document, not the behavior of the cache,
     * and a mock always returns a miss, that is, the path to the source.
     */
    @MockitoBean
    private ReservationVersionCache versionCache;

    @BeforeAll
    static void resetCache() {
        // The document is built once per test: springdoc caches it per group
        // and the context is shared between the methods of the class.
        document = null;
    }

    // ------------------------------------------------------------------
    // The document against the real routes
    // ------------------------------------------------------------------

    @Test
    @DisplayName("every documented operation exists, and every existing route is documented")
    void documentsExactlyTheRoutesTheApplicationExposes() throws Exception {
        Set<String> documented = operationsInDocument();

        // If the document came out empty, comparing two empty sets would prove
        // nothing.
        assertThat(documented).hasSize(5);

        assertThat(documented)
                .as("operations of the generated document versus registered routes")
                .isEqualTo(operationsInRuntime());
    }

    @Test
    @DisplayName("every operation declares all the status codes it can return")
    void documentsEveryStatusCodeTheApiCanReturn() throws Exception {
        JsonNode paths = document().get("paths");

        EXPECTED_STATUS_CODES.forEach((operation, expected) -> {
            String[] parts = operation.split(" ", 2);
            JsonNode responses = paths.get(parts[1]).get(parts[0]).get("responses");

            assertThat(fieldNames(responses))
                    .as("codes declared for %s", operation)
                    .containsExactlyInAnyOrderElementsOf(expected);
        });
    }

    @Test
    @DisplayName("errors are documented as problem+json and not as plain JSON")
    void documentsErrorsAsProblemJson() throws Exception {
        JsonNode paths = document().get("paths");

        EXPECTED_STATUS_CODES.forEach((operation, codes) -> {
            String[] parts = operation.split(" ", 2);
            JsonNode responses = paths.get(parts[1]).get(parts[0]).get("responses");

            codes.stream().filter(code -> code.startsWith("4")).forEach(code -> {
                JsonNode content = responses.get(code).get("content");
                assertThat(fieldNames(content))
                        .as("media type of error %s in %s", code, operation)
                        .containsExactly(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                assertThat(content.get(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                                .get("schema")
                                .get("$ref")
                                .asText())
                        .as("schema of error %s in %s", code, operation)
                        .endsWith("/Problem");
            });
        });
    }

    // ------------------------------------------------------------------
    // The two design details have to be documented
    // ------------------------------------------------------------------

    @Test
    @DisplayName("documents the query parameters of the listing one by one")
    void documentsEveryQueryParameterOfTheListing() throws Exception {
        // The listing receives an object and not separate parameters. If the
        // generator does not expand it, the document declares a single
        // object-shaped parameter and nobody can work out how to call the
        // endpoint: it passes the routes and codes tests, and the
        // documentation is useless anyway.
        JsonNode parameters =
                document().get("paths").get(RESERVATIONS).get("get").get("parameters");

        Set<String> names = new TreeSet<>();
        parameters.forEach(parameter -> names.add(parameter.get("name").asText()));

        assertThat(names)
                .containsExactlyInAnyOrder("userId", "status", "departureFrom", "departureTo", "page", "size", "sort");
        parameters.forEach(parameter -> assertThat(parameter.get("in").asText())
                .as("location of parameter %s", parameter.get("name").asText())
                .isEqualTo("query"));
    }

    @Test
    @DisplayName("the required collections of the request are documented as such")
    void documentsMinimumSizeOfRequiredCollections() throws Exception {
        // The API rejects with 400 a reservation without passengers or without
        // segments. If the document says minItems: 0, it is allowing something
        // that does not exist: a client generated from it would build requests
        // that always fail.
        assertThat(schema("CreateReservationRequest")
                        .get("properties")
                        .get("passengers")
                        .get("minItems")
                        .asInt())
                .as("minimum passengers")
                .isEqualTo(1);
        assertThat(schema("ItineraryRequest")
                        .get("properties")
                        .get("segments")
                        .get("minItems")
                        .asInt())
                .as("minimum segments")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("every operation has its own operationId: it is the method name in generated clients")
    void everyOperationHasItsOwnOperationId() throws Exception {
        JsonNode paths = document().get("paths");
        Set<String> operationIds = new TreeSet<>();

        paths.forEach(path -> path.forEach(
                operation -> operationIds.add(operation.get("operationId").asText())));

        assertThat(operationIds)
                .containsExactlyInAnyOrder(
                        "createReservation",
                        "getReservation",
                        "listReservations",
                        "updateReservation",
                        "cancelReservation");
    }

    @Test
    @DisplayName("documents the idempotency header as required on creation")
    void documentsTheIdempotencyKeyHeader() throws Exception {
        JsonNode header = parameterOf(RESERVATIONS, "post", ReservationController.IDEMPOTENCY_KEY_HEADER);

        assertThat(header).as("Idempotency-Key parameter in the POST").isNotNull();
        assertThat(header.get("in").asText()).isEqualTo("header");
        assertThat(header.get("required").asBoolean()).isTrue();
        assertThat(header.get("schema").get("format").asText()).isEqualTo("uuid");
    }

    @Test
    @DisplayName("documents If-Match as required in the operations that write")
    void documentsTheIfMatchHeader() throws Exception {
        for (String method : List.of("put", "delete")) {
            JsonNode header = parameterOf(RESERVATION, method, "If-Match");

            assertThat(header)
                    .as("If-Match parameter in the %s", method.toUpperCase(Locale.ROOT))
                    .isNotNull();
            assertThat(header.get("in").asText()).isEqualTo("header");
            assertThat(header.get("required").asBoolean()).isTrue();
        }
    }

    @Test
    @DisplayName("documents the ETag of the responses, which is what the client needs to write")
    void documentsTheETagResponseHeader() throws Exception {
        JsonNode paths = document().get("paths");

        assertThat(paths.get(RESERVATIONS)
                        .get("post")
                        .get("responses")
                        .get("201")
                        .get("headers")
                        .has("ETag"))
                .isTrue();
        assertThat(paths.get(RESERVATIONS)
                        .get("post")
                        .get("responses")
                        .get("201")
                        .get("headers")
                        .has("Location"))
                .isTrue();
        assertThat(paths.get(RESERVATION)
                        .get("get")
                        .get("responses")
                        .get("200")
                        .get("headers")
                        .has("ETag"))
                .isTrue();
        assertThat(paths.get(RESERVATION)
                        .get("put")
                        .get("responses")
                        .get("200")
                        .get("headers")
                        .has("ETag"))
                .isTrue();
        assertThat(paths.get(RESERVATION)
                        .get("delete")
                        .get("responses")
                        .get("200")
                        .get("headers")
                        .has("ETag"))
                .isTrue();
    }

    @Test
    @DisplayName("documents If-None-Match and the 304, which is what makes the conditional read usable")
    void documentsTheConditionalRead() throws Exception {
        // A 304 that the API returns and the document does not mention turns
        // the generated client into one that treats the response as an error.
        JsonNode header = parameterOf(RESERVATION, "get", "If-None-Match");

        assertThat(header).as("If-None-Match parameter in the GET").isNotNull();
        assertThat(header.get("in").asText()).isEqualTo("header");
        assertThat(header.get("required").asBoolean())
                .as("If-None-Match is optional, unlike If-Match")
                .isFalse();

        JsonNode notModified = document()
                .get("paths")
                .get(RESERVATION)
                .get("get")
                .get("responses")
                .get("304");
        assertThat(notModified).as("304 response declared").isNotNull();
        assertThat(notModified.get("headers").has("ETag")).isTrue();
    }

    @Test
    @DisplayName("the reservation representation exposes neither the version nor the idempotency key")
    void reservationSchemaHidesInternalDetails() throws Exception {
        Set<String> properties = fieldNames(schema("Reservation").get("properties"));

        assertThat(properties)
                .containsExactlyInAnyOrder(
                        "id", "status", "userId", "itinerary", "passengers", "createdAt", "updatedAt", "cancelledAt");
    }

    // ------------------------------------------------------------------
    // The error schema against a real error
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the error schema describes the body the application really returns")
    void errorSchemaMatchesARealErrorBody() throws Exception {
        when(getReservation.get(any())).thenThrow(new ReservationNotFoundException(ReservationId.of(999L)));

        JsonNode realBody = objectMapper.readTree(mockMvc.perform(get("/v1/reservations/999"))
                .andExpect(status().isNotFound())
                .andReturn()
                .getResponse()
                .getContentAsString());

        assertThat(fieldNames(realBody))
                .as("properties of a real 404, all declared in the Problem schema")
                .isSubsetOf(fieldNames(schema("Problem").get("properties")));
        assertThat(realBody.has("code")).isTrue();
    }

    @Test
    @DisplayName("the field-by-field validation detail is also declared")
    void validationErrorsAreDocumented() throws Exception {
        JsonNode realBody = objectMapper.readTree(mockMvc.perform(post(RESERVATIONS)
                        .header(ReservationController.IDEMPOTENCY_KEY_HEADER, "3f1a9c7e-0f6e-4a39-9d2c-8b5f0c1e7a44")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\": 1}"))
                .andExpect(status().isBadRequest())
                .andReturn()
                .getResponse()
                .getContentAsString());

        assertThat(realBody.has("errors")).isTrue();
        assertThat(fieldNames(realBody)).isSubsetOf(fieldNames(schema("Problem").get("properties")));
        assertThat(fieldNames(realBody.get("errors").get(0)))
                .as("fields of a real validation error, against the FieldError schema")
                .isSubsetOf(fieldNames(schema("FieldError").get("properties")));
    }

    // ------------------------------------------------------------------
    // Metadata
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the document identifies itself")
    void describesTheApiItself() throws Exception {
        JsonNode info = document().get("info");

        assertThat(info.get("title").asText()).isEqualTo("Flight Reservations API");
        assertThat(info.get("version").asText()).isEqualTo("1.0.0");

        // 3.0 and not 3.1, which is the springdoc 2.x default. The version is
        // pinned in application.yml: the versioned file in
        // docs/api/openapi.yaml declared 3.0.3 because it was converted by hand,
        // so the runtime and the published copy said different things.
        // Pinning it removes the manual step and the chance of them diverging.
        assertThat(document().get("openapi").asText()).startsWith("3.0");
    }

    @Test
    @DisplayName("the server is the host the document was requested from, not a fixed environment")
    void serverPointsAtWhoeverAskedForTheDocument() throws Exception {
        JsonNode servers = document().get("servers");

        assertThat(servers).isNotEmpty();
        servers.forEach(server -> {
            String url = server.get("url").asText();

            // Swagger UI runs against the first server in the document. With a
            // fixed list headed by production, testing from the local
            // environment would fire real requests against production.
            assertThat(url).as("server declared in the document").startsWith("http://localhost");

            // The routes already carry /v1: if the server also had it, it would
            // be duplicated in every request.
            assertThat(url).doesNotContain("/v1");
        });
    }

    // ------------------------------------------------------------------
    // Utilities
    // ------------------------------------------------------------------

    private Set<String> operationsInDocument() throws Exception {
        Set<String> operations = new TreeSet<>();
        JsonNode paths = document().get("paths");

        paths.fieldNames()
                .forEachRemaining(path -> paths.get(path)
                        .fieldNames()
                        .forEachRemaining(
                                method -> operations.add("%s %s".formatted(method.toUpperCase(Locale.ROOT), path))));

        return operations;
    }

    private Set<String> operationsInRuntime() {
        Set<String> operations = new TreeSet<>();

        handlerMapping.getHandlerMethods().forEach((info, handler) -> {
            if (!isOwnAdapter(handler)) {
                return;
            }
            for (String pattern : patternsOf(info)) {
                info.getMethodsCondition()
                        .getMethods()
                        .forEach(method -> operations.add("%s %s".formatted(method.name(), pattern)));
            }
        });

        return operations;
    }

    /** Leaves out what is not part of the API: springdoc, actuator, error pages. */
    private static boolean isOwnAdapter(HandlerMethod handler) {
        return handler.getBeanType().getPackageName().startsWith("com.twa.reservations.infrastructure.adapter.in.rest");
    }

    private static List<String> patternsOf(RequestMappingInfo info) {
        PathPatternsRequestCondition patterns = info.getPathPatternsCondition();
        if (patterns == null) {
            return List.copyOf(info.getPatternValues());
        }
        return patterns.getPatterns().stream().map(Object::toString).toList();
    }

    private JsonNode parameterOf(String path, String method, String name) throws Exception {
        JsonNode parameters = document().get("paths").get(path).get(method).get("parameters");
        if (parameters == null) {
            return null;
        }
        for (JsonNode parameter : parameters) {
            if (name.equals(parameter.get("name").asText())) {
                return parameter;
            }
        }
        return null;
    }

    private JsonNode schema(String name) throws Exception {
        JsonNode schema = document().get("components").get("schemas").get(name);
        assertThat(schema).as("schema %s in the document", name).isNotNull();
        return schema;
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new TreeSet<>();
        if (node != null) {
            Iterator<String> iterator = node.fieldNames();
            while (iterator.hasNext()) {
                names.add(iterator.next());
            }
        }
        return names;
    }

    /** The generated document, read only once per class. */
    private JsonNode document() throws Exception {
        if (document == null) {
            String json = mockMvc.perform(get(API_DOCS))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            document = objectMapper.readTree(json);
        }
        return document;
    }
}
