package com.mspportal.monitoring.provider;

import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderCredential;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.monitoring.provider.ZabbixApiException.Kind;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * How long Test Health takes when Zabbix cannot be reached (NET-03, IT-ZBX-03), on real sockets with shortened timeouts:
 * connect and read 300 ms, retries 100 ms then 200 ms. Each case is the network kind, never a credential error, and
 * takes three attempts: with the production values (10 s, 30 s, 1 s and 2 s) the same formula gives about 3 s for DNS
 * or a closed port, 33 s for a dropped connect and 93 s for a server that never answers; the 30 s Test Health deadline
 * (TO-18, last test) cuts the last two at 30 s.
 */
class ZabbixTestHealthTimingTest {

    static final long TIMEOUT = 300;
    static final long BACKOFF = 100; // waits 100 ms, then 200 ms
    static final long RETRY_WAITS = BACKOFF + 2 * BACKOFF;

    private final UUID connectionId = UUID.randomUUID();
    private final ProviderCredentialManager credentials = mock(ProviderCredentialManager.class);
    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);

    record Outcome(ZabbixApiException error, long millis) {
    }

    private Outcome testHealth(String baseUrl) {
        ProviderConnection connection = new ProviderConnection();
        connection.setBaseUrl(baseUrl);
        when(connections.findByIdNative(connectionId)).thenReturn(Optional.of(connection));
        ProviderCredential credential = new ProviderCredential();
        credential.setSecretValue("0123456789abcdef");
        when(credentials.getCredential(connectionId)).thenReturn(Optional.of(credential));
        ZabbixClient client = new ZabbixClient(credentials, connections, new RestTemplateBuilder());
        client.retryBackoffMillis = BACKOFF;
        client.requestFactory.connectTimeout = Duration.ofMillis(TIMEOUT);
        client.requestFactory.readTimeout = Duration.ofMillis(TIMEOUT);

        long start = System.nanoTime();
        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> client.testConnection(connectionId));
        return new Outcome(e, (System.nanoTime() - start) / 1_000_000);
    }

    private static void assertNetworkErrorWithin(Outcome o, long atLeast, long below) {
        assertEquals(Kind.NETWORK, o.error().getKind(), o.error().getMessage());
        assertTrue(o.millis() >= atLeast && o.millis() < below, o.millis() + " ms, expected " + atLeast + "–" + below + " ms");
    }

    @Test
    void aNameThatDoesNotResolveFailsFastAfterThreeAttempts() {
        Outcome o = testHealth("http://zbx.invalid/"); // .invalid never resolves (RFC 2606)

        assertNetworkErrorWithin(o, RETRY_WAITS, RETRY_WAITS + 1000);
    }

    @Test
    void aClosedPortFailsFastAfterThreeAttempts() throws IOException {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }

        Outcome o = testHealth("http://127.0.0.1:" + port + "/");

        assertNetworkErrorWithin(o, RETRY_WAITS, RETRY_WAITS + 1000);
    }

    @Test
    void aConnectThatIsNeverAnsweredTakesThreeConnectTimeouts() {
        Outcome o = testHealth("http://10.255.255.1/"); // non-routable: dropped where the network black-holes it
        Assumptions.assumeTrue(o.millis() >= 3 * TIMEOUT, "this network refuses 10.255.255.1 at once instead of dropping it");

        assertNetworkErrorWithin(o, 3 * TIMEOUT + RETRY_WAITS, 3 * TIMEOUT + RETRY_WAITS + 1500);
    }

    @Test
    void aServerThatAcceptsButNeverAnswersTakesThreeReadTimeouts() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        List<Socket> held = new ArrayList<>();
        try (ServerSocket silent = new ServerSocket(0)) {
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        held.add(silent.accept()); // reads nothing, answers nothing
                        accepted.incrementAndGet();
                    }
                } catch (IOException closed) {
                    // the test is over
                }
            });

            Outcome o = testHealth("http://127.0.0.1:" + silent.getLocalPort() + "/");

            assertNetworkErrorWithin(o, 3 * TIMEOUT + RETRY_WAITS, 3 * TIMEOUT + RETRY_WAITS + 1500);
            assertEquals(3, accepted.get(), "apiinfo.version tried three times; no authenticated call follows");
        } finally {
            for (Socket s : held) {
                s.close();
            }
        }
    }

    /**
     * TO-18: Test Health has an overall deadline (30 s in production), so a server that accepts and never answers no longer
     * holds the admin for three read timeouts (~93 s). With the production read timeout and a 3 s deadline it gives up at
     * about 3 s, as a time-out.
     */
    @Test
    void testHealthGivesUpAtItsDeadlineWhateverTheTimeouts() throws Exception {
        try (ServerSocket silent = new ServerSocket(0)) {
            List<Socket> held = new ArrayList<>();
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) held.add(silent.accept());
                } catch (IOException closed) {
                    // the test is over
                }
            });
            ProviderConnection connection = new ProviderConnection();
            connection.setBaseUrl("http://127.0.0.1:" + silent.getLocalPort() + "/");
            when(connections.findByIdNative(connectionId)).thenReturn(Optional.of(connection));
            ProviderCredential credential = new ProviderCredential();
            credential.setSecretValue("0123456789abcdef");
            when(credentials.getCredential(connectionId)).thenReturn(Optional.of(credential));
            ZabbixClient client = new ZabbixClient(credentials, connections, new RestTemplateBuilder()); // 10 s connect, 30 s read
            client.testHealthDeadline = Duration.ofSeconds(3);

            long start = System.nanoTime();
            ZabbixApiException e = assertTimeoutPreemptively(Duration.ofSeconds(6),
                    () -> assertThrows(ZabbixApiException.class, () -> client.testConnection(connectionId)));
            long millis = (System.nanoTime() - start) / 1_000_000;

            assertEquals(Kind.DEADLINE, e.getKind(), e.getMessage());
            assertTrue(millis >= 2_900 && millis < 4_500, millis + " ms");
            for (Socket s : held) s.close();
        }
    }
}
