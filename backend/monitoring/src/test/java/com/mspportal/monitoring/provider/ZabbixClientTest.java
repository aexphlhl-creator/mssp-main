package com.mspportal.monitoring.provider;

import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderCredential;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.monitoring.provider.ZabbixApiException.Kind;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.web.client.MockServerRestTemplateCustomizer;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Inline responses follow the Zabbix 6.0–7.4 API reference, with error texts copied from the Zabbix sources.
 * Payloads captured from the real lab (lab/zabbix) live under src/test/resources/zabbix/.
 */
class ZabbixClientTest {

    private static final String URL = "http://zbx.test/api_jsonrpc.php";
    private static final String HOSTS = """
            [{"hostid":"10","host":"lab-agent-1","name":"lab-agent-1","status":"0","maintenance_status":"0","active_available":"0",
              "interfaces":[{"interfaceid":"1","ip":"","dns":"lab-agent-1","useip":"0","type":"1","main":"1","available":"1","error":""}]},
             {"hostid":"20","host":"lab-offline-host","name":"lab-offline-host","status":"0","maintenance_status":"0","active_available":"0",
              "interfaces":[{"interfaceid":"2","ip":"","dns":"lab-offline-host","useip":"0","type":"1","main":"1","available":"2","error":"Get value from agent failed"}]}]""";

    private final UUID connectionId = UUID.randomUUID();
    private final ProviderCredentialManager credentials = mock(ProviderCredentialManager.class);
    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private MockRestServiceServer server;
    private ZabbixClient client;

    @BeforeEach
    void setUp() {
        ProviderConnection connection = new ProviderConnection();
        connection.setBaseUrl("http://zbx.test/");
        when(connections.findByIdNative(connectionId)).thenReturn(Optional.of(connection));
        MockServerRestTemplateCustomizer customizer = new MockServerRestTemplateCustomizer();
        client = new ZabbixClient(credentials, connections, new RestTemplateBuilder(customizer));
        client.retryBackoffMillis = 0;
        server = customizer.getServer();
    }

    private void secret(String value) {
        ProviderCredential credential = new ProviderCredential();
        credential.setSecretValue(value);
        when(credentials.getCredential(connectionId)).thenReturn(Optional.of(credential));
    }

    private ResponseActions expect(String rpcMethod) {
        return server.expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.method").value(rpcMethod));
    }

    private static String ok(String resultJson) {
        return "{\"jsonrpc\":\"2.0\",\"result\":" + resultJson + ",\"id\":1}";
    }

    private static String error(int code, String message, String data) {
        return "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":" + code + ",\"message\":\"" + message + "\",\"data\":\"" + data + "\"},\"id\":1}";
    }

    private void version(String version) {
        expect("apiinfo.version")
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andExpect(jsonPath("$.auth").doesNotExist())
                .andRespond(withSuccess(ok("\"" + version + "\""), MediaType.APPLICATION_JSON));
    }

    @Test
    void apiTokenOnCurrentZabbixUsesBearerHeaderOnly() {
        secret("0123456789abcdef");
        version("7.4.2");
        expect("host.get")
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer 0123456789abcdef"))
                .andExpect(jsonPath("$.auth").doesNotExist())
                .andExpect(jsonPath("$.params.selectInterfaces").isArray())
                .andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));

        List<Map<String, Object>> hosts = client.getHosts(connectionId, null);

        assertEquals(2, hosts.size());
        server.verify();
    }

    @Test
    void passwordLoginBefore64SendsAuthPropertyInBody() {
        secret("msp-api:pa:ss");
        version("6.0.30");
        expect("user.login")
                .andExpect(jsonPath("$.params.username").value("msp-api"))
                .andExpect(jsonPath("$.params.password").value("pa:ss"))
                .andExpect(jsonPath("$.auth").doesNotExist())
                .andRespond(withSuccess(ok("\"session-1\""), MediaType.APPLICATION_JSON));
        expect("host.get")
                .andExpect(jsonPath("$.auth").value("session-1"))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess(ok("[]"), MediaType.APPLICATION_JSON));

        assertTrue(client.getHosts(connectionId, null).isEmpty());
        server.verify();
    }

    @Test
    void expiredLoginSessionIsRenewedOnce() {
        secret("msp-api:secret");
        version("7.0.5");
        expect("user.login").andRespond(withSuccess(ok("\"session-1\""), MediaType.APPLICATION_JSON));
        expect("host.get")
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer session-1"))
                .andRespond(withSuccess(error(-32602, "Invalid params.", "Session terminated, re-login, please."), MediaType.APPLICATION_JSON));
        version("7.0.5");
        expect("user.login").andRespond(withSuccess(ok("\"session-2\""), MediaType.APPLICATION_JSON));
        expect("host.get")
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer session-2"))
                .andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));

        assertEquals(2, client.getHosts(connectionId, null).size());
        server.verify();
    }

    @Test
    void rejectedApiTokenIsAnAuthErrorWithoutRetry() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("host.get").andRespond(withSuccess(error(-32602, "Invalid params.", "Not authorized."), MediaType.APPLICATION_JSON));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.getHosts(connectionId, null));

        assertEquals(Kind.AUTH, e.getKind());
        server.verify();
    }

    /** AE-17: a connection saved without a credential fails as an auth error before anything is sent. */
    @Test
    void noCredentialIsAnAuthErrorAndNothingIsSent() {
        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.getHosts(connectionId, null));

        assertEquals(Kind.AUTH, e.getKind());
        assertTrue(e.getMessage().startsWith("No credential configured"), e.getMessage());
        assertFalse(e.isTransient(), "not retried");
        server.verify(); // no request at all
    }

    /** AE-18: a credential the key cannot decrypt (msp.credentials.key changed) stops the call with its own sentence, nothing sent. */
    @Test
    void anUndecryptableCredentialStopsTheCallAndNothingIsSent() {
        when(credentials.getCredential(connectionId))
                .thenThrow(new IllegalStateException("Provider credential could not be decrypted (wrong msp.credentials.key?)"));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> client.getHosts(connectionId, null));

        assertEquals("Provider credential could not be decrypted (wrong msp.credentials.key?)", e.getMessage());
        server.verify();
    }

    @Test
    void invalidParamsDoNotTriggerAnotherLogin() {
        secret("msp-api:secret");
        version("7.0.5");
        expect("user.login").andRespond(withSuccess(ok("\"session-1\""), MediaType.APPLICATION_JSON));
        expect("host.get").andRespond(withSuccess(
                error(-32602, "Invalid params.", "Invalid parameter \\\"/output/1\\\": value must be one of \\\"hostid\\\"."), MediaType.APPLICATION_JSON));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.getHosts(connectionId, null));

        assertEquals(Kind.INVALID_REQUEST, e.getKind());
        server.verify();
    }

    @Test
    void wrongPasswordIsAnAuthError() {
        secret("msp-api:wrong");
        version("7.0.5");
        expect("user.login").andRespond(withSuccess(
                error(-32602, "Invalid params.", "Incorrect user name or password or account is temporarily blocked."), MediaType.APPLICATION_JSON));

        assertEquals(Kind.AUTH, assertThrows(ZabbixApiException.class, () -> client.testConnection(connectionId)).getKind());
        server.verify();
    }

    @Test
    void serverErrorsAreRetried() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("host.get").andRespond(withServerError());
        expect("host.get").andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));

        assertEquals(2, client.getHosts(connectionId, null).size());
        server.verify();
    }

    @Test
    void htmlInsteadOfJsonPointsAtTheBaseUrl() {
        secret("0123456789abcdef");
        expect("apiinfo.version").andRespond(withSuccess("<html>login page</html>", MediaType.TEXT_HTML));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.testConnection(connectionId));

        assertEquals(Kind.INVALID_REQUEST, e.getKind());
        assertTrue(e.getMessage().contains("check the base URL"));
    }

    @Test
    void testConnectionReturnsVersionAfterAnAuthenticatedRead() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("host.get")
                .andExpect(jsonPath("$.params.limit").value(1))
                .andRespond(withSuccess(ok("[{\"hostid\":\"10\"}]"), MediaType.APPLICATION_JSON));

        assertEquals("7.0.5", client.testConnection(connectionId));
        server.verify();
        verify(connections).recordProviderVersion(connectionId, "7.0.5");
    }

    @Test
    void componentItemsAreFilteredByTagAndPercentUnit() {
        secret("0123456789abcdef");
        version("7.4.0");
        expect("item.get")
                .andExpect(jsonPath("$.params.evaltype").value(2))
                .andExpect(jsonPath("$.params.tags[0].tag").value("component"))
                .andExpect(jsonPath("$.params.tags[0].operator").value(1))
                .andExpect(jsonPath("$.params.tags[*].value").value(org.hamcrest.Matchers.contains("cpu", "memory")))
                .andExpect(jsonPath("$.params.filter.units").value("%"))
                .andExpect(jsonPath("$.params.selectTags").isArray())
                .andRespond(withSuccess(ok("[]"), MediaType.APPLICATION_JSON));

        assertTrue(client.getComponentPercentItems(connectionId, List.of("10"), "cpu", "memory").isEmpty());
        assertTrue(client.getComponentPercentItems(connectionId, List.of()).isEmpty(), "no hosts, no call");
        server.verify();
    }

    @Test
    void itemsForSeveralHostsComeFromOneCall() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("item.get")
                .andExpect(jsonPath("$.params.hostids.length()").value(2))
                .andExpect(jsonPath("$.params.filter.state").value(0))
                .andExpect(jsonPath("$.params.selectPreprocessing[0]").value("type")) // traffic is read by its steps
                .andRespond(withSuccess(ok("""
                        [{"itemid":"1","hostid":"10","key_":"system.cpu.util","lastvalue":"12.5","lastclock":"1760500000"},
                         {"itemid":"2","hostid":"20","key_":"system.cpu.util","lastvalue":"3.1","lastclock":"1760500000"}]"""),
                        MediaType.APPLICATION_JSON));

        assertEquals(2, client.getItems(connectionId, List.of("10", "20")).size());
        server.verify();
    }

    @Test
    void itemKeyPrefixesUseAnyMatchSearch() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("item.get")
                .andExpect(jsonPath("$.params.search.key_.length()").value(2))
                .andExpect(jsonPath("$.params.startSearch").value(true))
                .andExpect(jsonPath("$.params.searchByAny").value(true))
                .andRespond(withSuccess(ok("[]"), MediaType.APPLICATION_JSON));

        assertTrue(client.getItems(connectionId, List.of("10"), "system.cpu.util", "vm.memory.util").isEmpty());
        server.verify();
    }

    @Test
    void problemsOfSeveralHostsGetHostIdsFromTriggers() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("problem.get")
                .andExpect(jsonPath("$.params.recent").value(true))
                .andRespond(withSuccess(ok("""
                        [{"eventid":"501","objectid":"100","name":"Lab test value is too high","severity":"4","r_eventid":"0"},
                         {"eventid":"502","objectid":"200","name":"Zabbix agent is not available","severity":"3","r_eventid":"0"}]"""),
                        MediaType.APPLICATION_JSON));
        expect("trigger.get")
                .andExpect(jsonPath("$.params.selectHosts[0]").value("hostid"))
                .andRespond(withSuccess(ok("""
                        [{"triggerid":"100","hosts":[{"hostid":"10"}]},{"triggerid":"200","hosts":[{"hostid":"20"}]}]"""),
                        MediaType.APPLICATION_JSON));

        List<Map<String, Object>> problems = client.getProblems(connectionId, List.of("10", "20"));

        assertEquals(List.of("10"), problems.get(0).get("hostids"));
        assertEquals(List.of("20"), problems.get(1).get("hostids"));
        server.verify();
    }

    @Test
    void problemsOfOneHostNeedNoTriggerLookup() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("problem.get").andRespond(withSuccess(ok("""
                [{"eventid":"501","objectid":"100","name":"Lab test value is too high","severity":"4","r_eventid":"0"}]"""),
                MediaType.APPLICATION_JSON));

        assertEquals(List.of("10"), client.getProblems(connectionId, List.of("10")).get(0).get("hostids"));
        server.verify();
    }

    /** Fixtures captured from the real lab by lab/zabbix/setup_lab.py. */
    private static String fixture(String version, String name) throws IOException {
        try (InputStream in = ZabbixClientTest.class.getResourceAsStream("/zabbix/" + version + "/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.0", "7.4"})
    void capturedHostsAndProblemsParse(String version) throws IOException {
        secret("0123456789abcdef");
        expect("apiinfo.version").andRespond(withSuccess(fixture(version, "apiinfo.version.json"), MediaType.APPLICATION_JSON));
        expect("host.get")
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer 0123456789abcdef"))
                .andRespond(withSuccess(fixture(version, "host.get.json"), MediaType.APPLICATION_JSON));
        expect("problem.get").andRespond(withSuccess(fixture(version, "problem.get.json"), MediaType.APPLICATION_JSON));
        expect("trigger.get").andRespond(withSuccess(fixture(version, "trigger.get.json"), MediaType.APPLICATION_JSON));

        List<Map<String, Object>> hosts = client.getHosts(connectionId, null);
        List<String> hostIds = hosts.stream().map(h -> (String) h.get("hostid")).toList();
        List<Map<String, Object>> problems = client.getProblems(connectionId, hostIds);

        assertEquals(3, hosts.size());
        assertTrue(hosts.stream().allMatch(h -> h.get("interfaces") instanceof List<?>));
        assertFalse(problems.isEmpty());
        for (Map<String, Object> problem : problems) {
            List<?> owners = (List<?>) problem.get("hostids");
            assertFalse(owners.isEmpty(), "problem without host: " + problem);
            assertTrue(hostIds.containsAll(owners));
        }
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.0", "7.4"})
    void capturedErrorsAreClassified(String version) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        Map<?, ?> invalidToken = (Map<?, ?>) mapper.readValue(fixture(version, "error.invalid-token.json"), Map.class).get("error");
        Map<?, ?> loginFailed = (Map<?, ?>) mapper.readValue(fixture(version, "error.login-failed.json"), Map.class).get("error");
        Map<?, ?> legacyAuth = mapper.readValue(fixture(version, "legacy-auth-property.json"), Map.class);

        assertEquals(Kind.AUTH, ZabbixApiException.fromError("host.get", invalidToken).getKind());
        assertEquals(Kind.AUTH, ZabbixApiException.fromError("user.login", loginFailed).getKind());
        // Why the client sends a Bearer header: from 7.2 a body "auth" property is rejected outright.
        assertEquals(ZabbixClient.atLeast(version, 7, 2), legacyAuth.containsKey("error"));
    }

    @Test
    void credentialFormats() {
        ZabbixClient.Credential token = client.parseCredential("{\"token\":\"abc\"}");
        assertEquals("abc", token.apiToken());

        ZabbixClient.Credential json = client.parseCredential("{\"username\":\"u\",\"password\":\"p\"}");
        assertNull(json.apiToken());
        assertEquals("u", json.username());
        assertEquals("p", json.password());

        ZabbixClient.Credential colon = client.parseCredential("u:pa:ss");
        assertEquals("u", colon.username());
        assertEquals("pa:ss", colon.password());

        assertEquals("abc", client.parseCredential(" abc ").apiToken());
        assertEquals(Kind.AUTH, assertThrows(ZabbixApiException.class, () -> client.parseCredential("{not json")).getKind());
        assertEquals(Kind.AUTH, assertThrows(ZabbixApiException.class, () -> client.parseCredential("  ")).getKind());
    }

    @Test
    void versionAndUrlHelpers() {
        assertTrue(ZabbixClient.atLeast("6.4.0", 6, 4));
        assertTrue(ZabbixClient.atLeast("7.0.5", 6, 4));
        assertFalse(ZabbixClient.atLeast("6.0.30", 6, 4));
        assertTrue(ZabbixClient.atLeast("7.4.0rc1", 6, 4));
        assertEquals(URL, ZabbixClient.apiUrl("http://zbx.test"));
        assertEquals(URL, ZabbixClient.apiUrl(" http://zbx.test/api_jsonrpc.php "));
    }

    @Test
    void sessionIsReusedWhileTheConnectionIsUnchanged() {
        secret("token-a");
        version("7.0.31"); // asked once: a second apiinfo.version would be an unexpected request
        expect("host.get").andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));
        expect("host.get").andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));

        client.getHosts(connectionId, null);
        client.getHosts(connectionId, null);

        server.verify();
    }

    @Test
    void savedNewTokenIsUsedWithoutTestingTheConnection() {
        secret("token-a");
        version("7.0.31");
        expect("host.get").andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer token-a"))
                .andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));
        version("7.0.31");
        expect("host.get").andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer token-b"))
                .andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));

        client.getHosts(connectionId, null);
        secret("token-b"); // what Edit -> Save does
        client.getHosts(connectionId, null);

        server.verify();
    }

    @Test
    void savedNewBaseUrlSendsToTheNewServer() {
        secret("token-a");
        version("7.0.31");
        expect("host.get").andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));
        String otherUrl = "http://other-zbx.test/api_jsonrpc.php";
        server.expect(requestTo(otherUrl)).andExpect(jsonPath("$.method").value("apiinfo.version"))
                .andRespond(withSuccess(ok("\"7.4.2\""), MediaType.APPLICATION_JSON));
        server.expect(requestTo(otherUrl)).andExpect(jsonPath("$.method").value("host.get"))
                .andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));

        client.getHosts(connectionId, null);
        connections.findByIdNative(connectionId).orElseThrow().setBaseUrl("http://other-zbx.test");
        client.getHosts(connectionId, null);

        server.verify();
    }

    @Test
    void historyAsksForOneValueTypeOverAHalfOpenRangeOldestFirst() {
        secret("0123456789abcdef");
        version("7.0.5");
        Instant from = Instant.parse("2026-10-16T09:50:00Z");
        Instant to = Instant.parse("2026-10-16T10:10:00Z");
        expect("history.get")
                .andExpect(jsonPath("$.params.history").value(0))
                .andExpect(jsonPath("$.params.itemids[0]").value("101"))
                .andExpect(jsonPath("$.params.output[2]").value("ns"))
                .andExpect(jsonPath("$.params.time_from").value(from.getEpochSecond()))
                .andExpect(jsonPath("$.params.time_till").value(to.getEpochSecond() - 1)) // a value at "to" is the next range's
                .andExpect(jsonPath("$.params.sortfield").value("clock"))
                .andExpect(jsonPath("$.params.sortorder").value("ASC"))
                .andExpect(jsonPath("$.params.limit").value(10_000))
                .andRespond(withSuccess(ok("[{\"itemid\":\"101\",\"clock\":\"1760608500\",\"ns\":\"5\",\"value\":\"12.5\"}]"),
                        MediaType.APPLICATION_JSON));

        List<Map<String, Object>> rows = client.getHistory(connectionId, List.of("101"), 0, from, to, 10_000, null);

        assertEquals("12.5", rows.get(0).get("value"));
        server.verify();
    }

    @Test
    void historyIsTriedTwiceAtMost() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("history.get").andRespond(withServerError());
        expect("history.get").andRespond(withServerError()); // a third request would fail the test as unexpected

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.getHistory(connectionId, List.of("1"), 0,
                Instant.EPOCH, Instant.EPOCH.plusSeconds(60), 10, null));

        assertEquals(Kind.SERVER, e.getKind());
        server.verify();
    }

    @Test
    void noAttemptOrRetryWithLessThanTwoSecondsLeft() {
        secret("0123456789abcdef");
        Instant tooLate = Instant.now().plusMillis(1500);
        assertEquals(Kind.DEADLINE, assertThrows(ZabbixApiException.class,
                () -> client.getItems(connectionId, List.of("10"), tooLate)).getKind(), "not even the login starts");

        version("7.0.5");
        expect("host.get").andRespond(withServerError()); // retryable, but waiting 4 s leaves less than 2 s
        client.retryBackoffMillis = 4000;
        Instant soon = Instant.now().plusMillis(5000); // up to 3 s of slack for the login on a busy machine
        ZabbixApiException e = assertThrows(ZabbixApiException.class,
                () -> client.call(connectionId, "host.get", Map.of(), soon, 3));

        assertEquals(Kind.DEADLINE, e.getKind());
        assertEquals(Kind.SERVER, ((ZabbixApiException) e.getCause()).getKind(), "the real error stays as the cause");
        server.verify();
    }

    /** A real HTTP server that answers the version, then sends one byte per 500 ms: never idle long enough for a read timeout. */
    @Test
    void slowDripResponseIsCutAtTheDeadline() throws IOException, InterruptedException {
        CountDownLatch closed = new CountDownLatch(1);
        HttpServer drip = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        drip.createContext("/api_jsonrpc.php", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if (body.contains("apiinfo.version")) {
                byte[] answer = ok("\"7.0.5\"").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, 0); // chunked
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 0; i < 60; i++) {
                    out.write(' '); // JSON whitespace: the parser keeps waiting for the value
                    out.flush();
                    Thread.sleep(500);
                }
            } catch (IOException | InterruptedException closedByClient) {
                closed.countDown();
            }
        });
        drip.setExecutor(Executors.newCachedThreadPool());
        drip.start();
        try {
            UUID dripConnection = UUID.randomUUID();
            ProviderConnection connection = new ProviderConnection();
            connection.setBaseUrl("http://127.0.0.1:" + drip.getAddress().getPort() + "/");
            when(connections.findByIdNative(dripConnection)).thenReturn(Optional.of(connection));
            ProviderCredential credential = new ProviderCredential();
            credential.setSecretValue("0123456789abcdef");
            when(credentials.getCredential(dripConnection)).thenReturn(Optional.of(credential));
            ZabbixClient real = new ZabbixClient(credentials, connections, new RestTemplateBuilder());
            Instant deadline = Instant.now().plusSeconds(3);

            ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> real.getHistory(dripConnection, List.of("1"), 0,
                    Instant.EPOCH, Instant.EPOCH.plusSeconds(60), 10, deadline));

            long late = Duration.between(deadline, Instant.now()).toMillis();
            assertEquals(Kind.DEADLINE, e.getKind());
            assertTrue(late < 500, "stopped " + late + " ms after the deadline");
            assertTrue(closed.await(3, TimeUnit.SECONDS), "the abandoned request closed its connection too");
        } finally {
            drip.stop(0);
        }
    }

    // ── A result that is not a list is a protocol error, never "Zabbix has nothing" (HOST-05) ──
    // Taken as empty, a bad host.get turned every device STALE and a bad problem.get resolved every open alert.

    /** What a proxy or broken server may send instead of a list: an object, a string, null, or no result at all. */
    static final List<String> NOT_A_LIST = List.of(ok("{}"), ok("\"x\""), ok("null"), "{\"jsonrpc\":\"2.0\",\"id\":1}");
    static final List<String> LIST_CALLS = List.of("host.get", "problem.get", "item.get", "history.get", "hostgroup.get");

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> listCallsAndNonListBodies() {
        return LIST_CALLS.stream().flatMap(rpc -> NOT_A_LIST.stream().map(body -> org.junit.jupiter.params.provider.Arguments.of(rpc, body)));
    }

    private List<Map<String, Object>> callReturningAList(String rpc) {
        return switch (rpc) {
            case "host.get" -> client.getHosts(connectionId, null);
            case "problem.get" -> client.getProblems(connectionId, List.of("10"));
            case "item.get" -> client.getItems(connectionId, List.of("10"), "system.cpu.util");
            case "history.get" -> client.getHistory(connectionId, List.of("100"), 0, Instant.now().minusSeconds(60), Instant.now(), 100, null);
            case "hostgroup.get" -> client.getHostGroups(connectionId);
            default -> throw new IllegalArgumentException(rpc);
        };
    }

    @ParameterizedTest(name = "{0} answering {1}")
    @org.junit.jupiter.params.provider.MethodSource("listCallsAndNonListBodies")
    void aResultThatIsNotAListIsAProtocolErrorNotAnEmptyList(String rpc, String body) {
        secret("0123456789abcdef");
        version("7.0.5");
        expect(rpc).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> callReturningAList(rpc));

        assertEquals(Kind.INVALID_REQUEST, e.getKind(), e.getMessage());
        assertTrue(e.getMessage().contains(rpc), e.getMessage());
        server.verify(); // asked once: a malformed answer is not retried
    }

    @ParameterizedTest
    @ValueSource(strings = {"host.get", "problem.get", "item.get", "history.get", "hostgroup.get"})
    void anEmptyListFromZabbixIsStillAnEmptyList(String rpc) {
        secret("0123456789abcdef");
        version("7.0.5");
        expect(rpc).andRespond(withSuccess(ok("[]"), MediaType.APPLICATION_JSON));

        assertEquals(List.of(), callReturningAList(rpc));
        server.verify();
    }

    // ── Only a real version opens a session (CON-05/06) ──
    // A missing or odd version used to count as "the newest Zabbix", so Test Health passed and stored "null".

    @ParameterizedTest(name = "apiinfo.version answering {0}")
    @ValueSource(strings = {"{\"jsonrpc\":\"2.0\",\"id\":1}", "{\"jsonrpc\":\"2.0\",\"result\":null,\"id\":1}",
            "{\"jsonrpc\":\"2.0\",\"result\":\"\",\"id\":1}", "{\"jsonrpc\":\"2.0\",\"result\":\"latest\",\"id\":1}",
            "{\"jsonrpc\":\"2.0\",\"result\":\"7\",\"id\":1}", "{\"jsonrpc\":\"2.0\",\"result\":7.0,\"id\":1}"})
    void testHealthRefusesAnAnswerWithoutAValidVersion(String body) {
        secret("0123456789abcdef");
        expect("apiinfo.version").andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.testConnection(connectionId));

        assertEquals(Kind.INVALID_REQUEST, e.getKind(), e.getMessage());
        assertTrue(e.getMessage().contains("apiinfo.version"), e.getMessage());
        server.verify(); // asked once, and no authenticated call follows
        verify(connections, never()).recordProviderVersion(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.0.31", "7.4.0", "7.4.0rc1", "6.0.40"})
    void realVersionsAreAccepted(String version) {
        secret("0123456789abcdef");
        version(version);
        expect("host.get").andRespond(withSuccess(ok("[{\"hostid\":\"10\"}]"), MediaType.APPLICATION_JSON));

        assertEquals(version, client.testConnection(connectionId));
        server.verify();
    }

    // ── Lỗi 3: a saved host group the account can no longer read stops the host list ──
    // Zabbix leaves the hosts of an unreadable (or deleted) group out of host.get, so they would look deleted.

    private void scope(String groupIds) {
        connections.findByIdNative(connectionId).orElseThrow().setScopeGroupIds(groupIds);
    }

    @Test
    void aSavedHostGroupNoLongerVisibleStopsTheHostListBeforeHostGet() {
        secret("0123456789abcdef");
        scope("22,23");
        version("7.0.5");
        expect("hostgroup.get")
                .andExpect(jsonPath("$.params.groupids[0]").value("22"))
                .andExpect(jsonPath("$.params.groupids[1]").value("23"))
                .andRespond(withSuccess(ok("[{\"groupid\":\"22\"}]"), MediaType.APPLICATION_JSON)); // 23: unreadable or deleted

        com.mspportal.integrationcore.exception.HostScopeUnreadableException e = assertThrows(
                com.mspportal.integrationcore.exception.HostScopeUnreadableException.class, () -> client.getHosts(connectionId, null));

        assertTrue(e.getMessage().contains("23") && !e.getMessage().contains("22,"), e.getMessage());
        server.verify(); // no host.get: its answer would leave the hosts of group 23 out
    }

    @Test
    void everySavedHostGroupVisibleReadsTheHostsOfTheScope() {
        secret("0123456789abcdef");
        scope("22,23");
        version("7.0.5");
        expect("hostgroup.get").andRespond(withSuccess(ok("[{\"groupid\":\"23\"},{\"groupid\":\"22\"}]"), MediaType.APPLICATION_JSON));
        expect("host.get")
                .andExpect(jsonPath("$.params.groupids[1]").value("23"))
                .andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));

        assertEquals(2, client.getHosts(connectionId, null).size());
        server.verify();
    }

    /** A connection whose groups all went to other connections reads no host: host.get without groupids answers every host. */
    @Test
    void aConnectionWithNoGroupAsksZabbixForNoHost() {
        secret("0123456789abcdef");
        connections.findByIdNative(connectionId).orElseThrow().setAllGroups(false);

        assertTrue(client.getHosts(connectionId, null).isEmpty());
        server.verify(); // no request at all
    }

    // ── Zabbix data cases (2026-10-21, low risk): ENV-07, ENV-08, PROB-09, FMT-03 ──

    /** ENV-07: a 4xx answer (no Zabbix there, or a proxy refusing) is not retried and points at the base URL. */
    @ParameterizedTest
    @ValueSource(ints = {401, 404})
    void aClientErrorStatusIsNotRetriedAndPointsAtTheBaseUrl(int status) {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("host.get").andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                .withStatus(org.springframework.http.HttpStatus.valueOf(status)));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.getHosts(connectionId, null));

        assertEquals(Kind.INVALID_REQUEST, e.getKind());
        assertTrue(e.getMessage().contains("check the base URL"), e.getMessage());
        server.verify(); // one host.get: no retry
    }

    /** ENV-08: HTTP 200 with an empty body is a server fault: tried three times, then reported as such. */
    @Test
    void anEmptyBodyIsAServerErrorAndIsRetried() {
        secret("0123456789abcdef");
        version("7.0.5");
        for (int attempt = 0; attempt < 3; attempt++) {
            expect("host.get").andRespond(withSuccess("", MediaType.APPLICATION_JSON));
        }

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.getHosts(connectionId, null));

        assertEquals(Kind.SERVER, e.getKind());
        assertTrue(e.getMessage().contains("empty response"), e.getMessage());
        server.verify();
    }

    /** ENV-07: 429 comes from a proxy limiting requests in front of Zabbix: retried like a server error. */
    @Test
    void tooManyRequestsIsRetried() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("host.get").andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                .withStatus(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS));
        expect("host.get").andRespond(withSuccess(ok(HOSTS), MediaType.APPLICATION_JSON));

        assertEquals(2, client.getHosts(connectionId, null).size());
        server.verify();
    }

    /** ENV-07: still limited after the retries: said as such, not "check the base URL", and without the proxy's page. */
    @Test
    void tooManyRequestsToTheEndSaysSo() {
        secret("0123456789abcdef");
        version("7.0.5");
        for (int attempt = 0; attempt < 3; attempt++) {
            expect("host.get").andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                    .withStatus(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS)
                    .body("<html><body>Rate limited by the gateway</body></html>").contentType(MediaType.TEXT_HTML));
        }

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.getHosts(connectionId, null));

        assertEquals(Kind.RATE_LIMITED, e.getKind());
        assertEquals("host.get: HTTP 429 Too Many Requests: Zabbix or a proxy in front of it is limiting requests", e.getMessage());
        server.verify();
    }

    /** PROB-09: a problem whose trigger is gone by the trigger.get call belongs to no host: never guessed. */
    @Test
    void aProblemWhoseTriggerIsGoneBelongsToNoHost() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("problem.get").andRespond(withSuccess(ok("""
                [{"eventid":"501","objectid":"100","name":"Lab test value is too high","severity":"4","r_eventid":"0"},
                 {"eventid":"502","objectid":"999","name":"Trigger deleted meanwhile","severity":"3","r_eventid":"0"}]"""),
                MediaType.APPLICATION_JSON));
        expect("trigger.get").andRespond(withSuccess(ok("""
                [{"triggerid":"100","hosts":[{"hostid":"10"}]}]"""), MediaType.APPLICATION_JSON));

        List<Map<String, Object>> problems = client.getProblems(connectionId, List.of("10", "20"));

        assertEquals(List.of("10"), problems.get(0).get("hostids"));
        assertEquals(List.of(), problems.get(1).get("hostids"));
        server.verify();
    }

    /** FMT-03: Vietnamese names and emoji in hosts and problems come through as written. */
    @Test
    void unicodeNamesComeThroughAsWritten() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("host.get").andRespond(withSuccess(ok("""
                [{"hostid":"10","host":"may-chu-hn","name":"Máy chủ Hà Nội 🖥","status":"0","interfaces":[]}]"""),
                MediaType.APPLICATION_JSON));
        expect("problem.get").andRespond(withSuccess(ok("""
                [{"eventid":"501","objectid":"100","name":"Ổ đĩa sắp đầy – còn 5%","severity":"4","r_eventid":"0"}]"""),
                MediaType.APPLICATION_JSON));

        assertEquals("Máy chủ Hà Nội 🖥", client.getHosts(connectionId, null).get(0).get("name"));
        assertEquals("Ổ đĩa sắp đầy – còn 5%", client.getProblems(connectionId, List.of("10")).get(0).get("name"));
        server.verify();
    }

    /** ENV-09: a list holding something other than objects is a protocol error, as a result that is not a list is. */
    @Test
    void aListOfNonObjectsIsAProtocolError() {
        secret("0123456789abcdef");
        version("7.0.5");
        expect("host.get").andRespond(withSuccess(ok("[\"abc\", 42]"), MediaType.APPLICATION_JSON));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.getHosts(connectionId, null));

        assertEquals(Kind.INVALID_REQUEST, e.getKind());
        assertTrue(e.getMessage().startsWith("host.get returned"), e.getMessage());
        server.verify();
    }
}
