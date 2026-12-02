package com.mspportal.application;

import com.mspportal.auth.security.JwtTokenProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * API errors never disclose internals: an unexpected error answers exactly "Something went wrong (ref xxxxxxxx)" and the
 * log has the details under the same ref, once; input the framework cannot read gets a fixed sentence; an ApiException
 * is sent as written with its status; database errors are classified by SQLSTATE without SQL, names or values. Bodies
 * stay plain text (the frontend's errorText reads them). Secrets here are synthetic.
 */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class ErrorDisclosureTest {

    static final Pattern GENERIC = Pattern.compile("^Something went wrong \\(ref ([0-9a-f]{8})\\)$");
    static final List<String> INTERNALS = List.of("java.", "com.mspportal", "Exception", "SQL", "insert into", "devices",
            "hostname", "devices_hostname_key", "web-01", "10.0.0.7", "TEST_PASSWORD_456", "TEST_BEARER_TOKEN_789",
            "TEST_API_KEY_123", "JSON parse error", "at org.", "at com.");

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider jwt;

    private String token(String role) {
        return jwt.generateToken("errors@test.com", role, "errors-test-" + UUID.randomUUID());
    }

    private MvcResult send(MockHttpServletRequestBuilder request) throws Exception {
        return send(request, token("ROLE_PLATFORM_ADMIN"));
    }

    private MvcResult send(MockHttpServletRequestBuilder request, String token) throws Exception {
        return mockMvc.perform(token == null ? request : request.header("Authorization", "Bearer " + token)).andReturn();
    }

    static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString();
    }

    static void assertPlainText(MvcResult r) {
        String type = r.getResponse().getContentType();
        assertTrue(type != null && type.startsWith(MediaType.TEXT_PLAIN_VALUE), "plain text, not " + type);
    }

    static void assertNothingInternal(MvcResult r) throws Exception {
        for (String leak : INTERNALS) {
            assertFalse(body(r).contains(leak), "leaks " + leak + ": " + body(r));
        }
    }

    /** The ref of a generic 500, after checking the exact format. */
    static String generic(MvcResult r) throws Exception {
        assertEquals(500, r.getResponse().getStatus(), body(r));
        Matcher m = GENERIC.matcher(body(r));
        assertTrue(m.matches(), "generic message expected, got: " + body(r));
        assertPlainText(r);
        return m.group(1);
    }

    // ── A. Unexpected errors: 500, exact generic text with a ref, nothing internal ──

    @ParameterizedTest
    @ValueSource(strings = {"internal", "sql", "npe", "null-message", "empty-message", "nested", "secrets", "db-42P01", "db-none"})
    void anUnexpectedErrorIsAGenericServerError(String kind) throws Exception {
        MvcResult r = send(get("/api/v1/test-errors/" + kind));

        generic(r);
        assertNothingInternal(r);
    }

    // ── B. Reference and logging ──

    @Test
    void theRefInTheResponseIsTheRefInTheLog(CapturedOutput output) throws Exception {
        String ref = generic(send(get("/api/v1/test-errors/internal")));

        assertTrue(output.getAll().contains("ref=" + ref), "the log names ref=" + ref);
    }

    @Test
    void twoFailedRequestsGetDifferentRefs() throws Exception {
        assertNotEquals(generic(send(get("/api/v1/test-errors/npe"))), generic(send(get("/api/v1/test-errors/npe"))));
    }

    @Test
    void oneFailedRequestLogsItsStackTraceExactlyOnce(CapturedOutput output) throws Exception {
        String marker = UUID.randomUUID().toString();

        generic(send(get("/api/v1/test-errors/marker").param("marker", marker)));

        assertEquals(1, count(output.getAll(), "java.lang.IllegalStateException: marker-" + marker), "one stack trace");
        assertTrue(output.getAll().contains("at com.mspportal.application.ErrorDisclosureTestController"), "with its frames");
    }

    @Test
    void theLogHasNoAuthorizationHeaderAndNoRequestBody(CapturedOutput output) throws Exception {
        String token = token("ROLE_PLATFORM_ADMIN");

        generic(send(post("/api/v1/test-errors/secret-body").contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"TEST_PASSWORD_456\",\"apiKey\":\"TEST_API_KEY_123\"}"), token));

        assertFalse(output.getAll().contains(token), "no Authorization header in the log");
        assertFalse(output.getAll().contains("TEST_PASSWORD_456"), "no request body in the log");
        assertFalse(output.getAll().contains("TEST_API_KEY_123"), "no request body in the log");
    }

    static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) {
            n++;
        }
        return n;
    }

    // ── C. Input the framework cannot read: 400 with a fixed sentence ──

    @Test
    void malformedJsonAndAnUnknownEnumValueAreAnInvalidBody() throws Exception {
        for (String json : List.of("{not json", "{\"name\":\"ok\",\"count\":1,\"colour\":\"PURPLE\"}")) {
            MvcResult r = send(post("/api/v1/test-errors/validated").contentType(MediaType.APPLICATION_JSON).content(json));
            assertEquals(400, r.getResponse().getStatus());
            assertEquals("Invalid request body", body(r));
            assertPlainText(r);
            assertNothingInternal(r);
        }
    }

    @Test
    void aValueOfTheWrongTypeNamesOnlyTheParameter() throws Exception {
        MvcResult uuid = send(get("/api/v1/test-errors/uuid/not-a-uuid"));
        MvcResult number = send(get("/api/v1/test-errors/param").param("count", "abc"));

        assertEquals(400, uuid.getResponse().getStatus());
        assertEquals("Invalid value for 'id'", body(uuid));
        assertEquals(400, number.getResponse().getStatus());
        assertEquals("Invalid value for 'count'", body(number));
        assertPlainText(uuid);
        assertPlainText(number);
    }

    @Test
    void aMissingParameterIsNamed() throws Exception {
        MvcResult r = send(get("/api/v1/test-errors/param"));

        assertEquals(400, r.getResponse().getStatus());
        assertEquals("Missing required parameter 'count'", body(r));
        assertPlainText(r);
    }

    @Test
    void aFailedValidationNamesTheFieldsButNotTheValues() throws Exception {
        MvcResult r = send(post("/api/v1/test-errors/validated").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"TEST_PASSWORD_456\",\"count\":0}"));

        assertEquals(400, r.getResponse().getStatus());
        assertEquals("Invalid value for 'count', 'name'", body(r));
        assertPlainText(r);
        assertNothingInternal(r);
    }

    /** The same on real endpoints: an alert id that is no UUID, a ticket status that does not exist. */
    @Test
    void realEndpointsAnswerTheSameSentences() throws Exception {
        MvcResult alert = send(patch("/api/v1/monitoring/alerts/abc/acknowledge"));
        MvcResult ticket = send(patch("/api/v1/tickets/" + UUID.randomUUID() + "/status").contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"NOPE\"}"));

        assertEquals("Invalid value for 'id'", body(alert));
        assertEquals("Invalid request body", body(ticket));
        assertNothingInternal(alert);
        assertNothingInternal(ticket);
    }

    /** F7: an alert status that does not exist is named, not explained. */
    @Test
    void anAlertStatusThatDoesNotExistIsNamed() throws Exception {
        MvcResult r = send(get("/api/v1/monitoring/alerts?status=FOO"));

        assertEquals(400, r.getResponse().getStatus());
        assertEquals("Invalid value for 'status'", body(r));
        assertNothingInternal(r);
    }

    // ── D. Intended errors and authorization ──

    @ParameterizedTest
    @CsvSource({"api-404,404,Widget not found", "api-400,400,Widget name is required", "api-403,403,You cannot change this widget",
            "api-409,409,Widget is not pending approval", "access-denied,403,Only MSP staff can assign tickets"})
    void anIntendedErrorIsSentAsWritten(String kind, int status, String message) throws Exception {
        MvcResult r = send(get("/api/v1/test-errors/" + kind));

        assertEquals(status, r.getResponse().getStatus());
        assertEquals(message, body(r));
        assertPlainText(r);
    }

    @Test
    void noTokenIs401AndAMissingRoleIs403() throws Exception {
        assertEquals(401, send(get("/api/v1/test-errors/admin-only"), null).getResponse().getStatus());
        assertEquals(403, send(get("/api/v1/test-errors/admin-only"), token("ROLE_CUSTOMER_ADMIN")).getResponse().getStatus());
        assertEquals(200, send(get("/api/v1/test-errors/admin-only")).getResponse().getStatus());
    }

    @Test
    void loginWithAWrongPasswordIsStill401WithItsSentence() throws Exception {
        MvcResult r = send(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"nobody@errors.test\",\"password\":\"TEST_PASSWORD_456\"}"), null);

        assertEquals(401, r.getResponse().getStatus());
        assertEquals("Invalid email or password", body(r));
    }

    /** The framework's own HTTP errors keep their status and standard reason; they are not unexpected. */
    @Test
    void anUnknownPathAndAWrongMethodKeepTheirStatus() throws Exception {
        MvcResult unknown = send(get("/api/v1/test-errors-nowhere"));
        MvcResult method = send(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/test-errors/uuid/"
                + UUID.randomUUID()));

        assertEquals(404, unknown.getResponse().getStatus(), body(unknown));
        assertEquals("Not Found", body(unknown));
        assertEquals(405, method.getResponse().getStatus(), body(method));
        assertEquals("Method Not Allowed", body(method));
    }

    // ── E. Database errors by SQLSTATE (found through the cause chain) ──

    @ParameterizedTest
    @CsvSource({"23505,409,The change conflicts with existing data", "23503,409,The change conflicts with existing data",
            "23502,400,Some of the data is not valid", "23514,400,Some of the data is not valid",
            "22001,400,Some of the data is not valid", "22P02,400,Some of the data is not valid"})
    void aDatabaseErrorIsClassifiedBySqlState(String sqlState, int status, String message) throws Exception {
        MvcResult r = send(get("/api/v1/test-errors/db-" + sqlState));

        assertEquals(status, r.getResponse().getStatus());
        assertEquals(message, body(r));
        assertPlainText(r);
        assertNothingInternal(r);
    }
}
