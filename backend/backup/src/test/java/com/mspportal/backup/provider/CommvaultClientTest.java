package com.mspportal.backup.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderCredential;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.time.Clock;
import java.net.InetAddress;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class CommvaultClientTest {
    private static final String ROOT = "https://commcell.example/commandcenter/api";
    private final UUID connectionId = UUID.randomUUID();
    private final ProviderCredentialManager credentials = mock(ProviderCredentialManager.class);
    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final RestTemplate http = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.createServer(http);
    private CommvaultClient client;

    @BeforeEach
    void setUp() {
        ProviderConnection connection = new ProviderConnection();
        connection.setBaseUrl(ROOT);
        when(connections.findById(connectionId)).thenReturn(Optional.of(connection));
        ProviderCredential credential = new ProviderCredential();
        credential.setSecretValue("{\"username\":\"operator\",\"password\":\"secret\",\"domain\":\"LAB\"}");
        when(credentials.getCredential(connectionId)).thenReturn(Optional.of(credential));
        client = new CommvaultClient(credentials, connections, http, new ObjectMapper(), Clock.systemUTC());
    }

    @Test
    void loginAndReadClientListWithCustomerManagedToken() {
        server.expect(requestTo(ROOT + "/Login"))
                .andExpect(method(org.springframework.http.HttpMethod.POST))
                .andExpect(jsonPath("$.username").value("operator"))
                .andExpect(jsonPath("$.password").value("c2VjcmV0"))
                .andExpect(jsonPath("$.domain").value("LAB"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Client"))
                .andExpect(header("Authtoken", "QSDK first"))
                .andRespond(withSuccess("{\"clientProperties\":[]}", MediaType.APPLICATION_JSON));
        client.testConnection(connectionId);
        assertEquals("QSDK first", client.getOrAuthenticateToken(connectionId));
        server.verify();
    }

    @Test
    void discoversClientIdentityWithoutImportingResources() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Client"))
                .andExpect(header("Authtoken", "QSDK first"))
                .andRespond(withSuccess("{\"clientProperties\":[{\"client\":{\"clientEntity\":{\"clientId\":2,\"clientName\":\"client001\",\"displayName\":\"Client 001\",\"hostName\":\"client001.example\",\"clientGUID\":\"guid-1\"}}}]}", MediaType.APPLICATION_JSON));
        var clients = client.listClients(connectionId);
        assertEquals(1, clients.size());
        assertEquals("2", clients.get(0).clientId());
        assertEquals("Client 001", clients.get(0).displayName());
        assertEquals("client001.example", clients.get(0).hostName());
        server.verify();
    }

    @Test
    void discoversSubclientsForSelectedClient() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Subclient?clientId=2"))
                .andExpect(header("Authtoken", "QSDK first"))
                .andRespond(withSuccess("{\"subClientProperties\":[{\"subClientEntity\":{\"subclientId\":7,\"subclientName\":\"default\",\"clientId\":2,\"backupsetName\":\"defaultBackupSet\",\"appName\":\"File System\",\"instanceName\":\"DefaultInstanceName\"}}]}", MediaType.APPLICATION_JSON));
        var subclients = client.listSubclients(connectionId, "2");
        assertEquals(1, subclients.size());
        assertEquals("7", subclients.get(0).subclientId());
        assertEquals("defaultBackupSet", subclients.get(0).backupsetName());
        server.verify();
    }

    @Test
    void previewsOnlyBackupJobsForRequestedClient() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup"))
                .andExpect(header("Authtoken", "QSDK first"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":42,\"jobType\":\"Backup\",\"status\":\"Completed\",\"jobStartTime\":1762100000,\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":43,\"jobType\":\"Download\",\"subclient\":{\"clientId\":2}}},"
                        + "{\"jobSummary\":{\"jobId\":44,\"jobType\":\"Backup\",\"subclient\":{\"clientId\":3}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        var result = client.listBackupJobs(connectionId, "2");
        assertEquals(3, result.totalRecords());
        assertEquals(1, result.jobs().size());
        assertEquals("42", result.jobs().get(0).jobId());
        assertEquals("8", result.jobs().get(0).subclientId());
        assertEquals("Completed", result.jobs().get(0).status());
        server.verify();
    }

    @Test
    void emptyBackupJobPageIsValid() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":0,\"jobs\":[]}", MediaType.APPLICATION_JSON));
        assertTrue(client.listBackupJobs(connectionId, "2").jobs().isEmpty());
        server.verify();
    }

    @Test
    void emptyBackupJobPageWithoutJobsArrayIsValid() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":0}", MediaType.APPLICATION_JSON));
        assertTrue(client.listBackupJobs(connectionId, "2").jobs().isEmpty());
        server.verify();
    }

    @Test
    void ignoresNonBackupOperationWithoutJobId() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":2,\"jobs\":["
                        + "{\"jobSummary\":{\"jobType\":\"Install Software\",\"subclient\":{\"clientId\":2}}},"
                        + "{\"jobSummary\":{\"jobId\":42,\"jobType\":\"Backup\",\"subclient\":{\"clientId\":2}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        assertEquals(1, client.listBackupJobs(connectionId, "2").jobs().size());
        server.verify();
    }

    @Test
    void rejectsSubclientFromAnotherClient() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Subclient?clientId=2"))
                .andRespond(withSuccess("{\"subClientProperties\":[{\"subClientEntity\":{\"subclientId\":7,\"subclientName\":\"default\",\"clientId\":3}}]}", MediaType.APPLICATION_JSON));
        assertThrows(IllegalStateException.class, () -> client.listSubclients(connectionId, "2"));
        server.verify();
    }

    @Test
    void loginErrorInSuccessfulHttpResponseIsReported() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"errList\":[{\"errorCode\":1116,\"errLogMessage\":\"Username/Password are incorrect\"}]}", MediaType.APPLICATION_JSON));
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> client.testConnection(connectionId));
        assertEquals("Commvault login failed: Username/Password are incorrect (error 1116).", error.getMessage());
        server.verify();
    }

    @Test
    void rejectedSessionIsRefreshedOnce() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK old\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Client"))
                .andExpect(header("Authtoken", "QSDK old"))
                .andRespond(withUnauthorizedRequest());
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK new\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Client"))
                .andExpect(header("Authtoken", "QSDK new"))
                .andRespond(withSuccess("{\"clientProperties\":[]}", MediaType.APPLICATION_JSON));
        client.testConnection(connectionId);
        assertEquals("QSDK new", client.getOrAuthenticateToken(connectionId));
        server.verify();
    }

    @Test
    void connectionTestUsesNewCredentialsInsteadOfCachedToken() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK old\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK new\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Client"))
                .andExpect(header("Authtoken", "QSDK new"))
                .andRespond(withSuccess("{\"clientProperties\":[]}", MediaType.APPLICATION_JSON));
        assertEquals("QSDK old", client.getOrAuthenticateToken(connectionId));
        client.testConnection(connectionId);
        server.verify();
    }

    @Test
    void permissionFailureIsReportedWithoutResponseBody() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Client"))
                .andRespond(withForbiddenRequest());
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> client.testConnection(connectionId));
        assertTrue(error.getMessage().contains("HTTP 403"));
        server.verify();
    }

    @Test
    void loginWithoutTokenDoesNotPassConnectionTest() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        assertTrue(assertThrows(IllegalStateException.class, () -> client.testConnection(connectionId))
                .getMessage().contains("no token"));
        server.verify();
    }

    @Test
    void invalidCredentialsAreRejectedBeforeHttpCall() {
        ProviderCredential credential = new ProviderCredential();
        credential.setSecretValue("password-without-user");
        when(credentials.getCredential(connectionId)).thenReturn(Optional.of(credential));
        assertTrue(assertThrows(IllegalStateException.class, () -> client.testConnection(connectionId))
                .getMessage().contains("username and password"));
        server.verify();
    }

    @Test
    void apiRootSupportsExplicitLegacyPath() {
        assertEquals(ROOT, CommvaultClient.apiRoot("https://commcell.example/"));
        assertEquals(ROOT, CommvaultClient.apiRoot("https://commcell.example/commandcenter"));
        assertEquals(ROOT, CommvaultClient.apiRoot("https://commcell.example/commandcenter/"));
        assertEquals("https://commcell.example/webconsole/api",
                CommvaultClient.apiRoot("https://commcell.example/webconsole/api/"));
        assertThrows(IllegalArgumentException.class, () -> CommvaultClient.apiRoot("https://user:secret@commcell.example"));
    }

    @Test
    void eachConnectionResolvesItsOwnPrivateAddress() throws Exception {
        var first = CommvaultClient.dnsResolver("dc01.lab.local", "192.168.1.123");
        var second = CommvaultClient.dnsResolver("dc01.lab.local", "192.168.1.124");
        assertEquals(InetAddress.getByName("192.168.1.123"), first.resolve("dc01.lab.local")[0]);
        assertEquals(InetAddress.getByName("192.168.1.124"), second.resolve("dc01.lab.local")[0]);
        assertEquals("dc01.lab.local", first.resolveCanonicalHostname("dc01.lab.local"));
    }

    @Test
    void listAllBackupJobs_multiPagePagination_fetchesAllRecordsAndIncludesOneTouchBackup() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1: offset 0, limit 2
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andExpect(header("Authtoken", "QSDK first"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":101,\"jobType\":\"Backup\",\"status\":\"Completed\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":102,\"jobType\":\"1-Touch Backup\",\"status\":\"Completed\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2: offset 2, limit 2
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andExpect(header("Authtoken", "QSDK first"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":103,\"jobType\":\"Backup\",\"status\":\"Completed\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));

        var result = client.listAllBackupJobs(connectionId, "2", 10, 2, null);
        assertEquals(3, result.totalRecords());
        assertEquals(3, result.jobs().size());
        assertEquals("101", result.jobs().get(0).jobId());
        assertEquals("102", result.jobs().get(1).jobId());
        assertEquals("103", result.jobs().get(2).jobId());
        server.verify();
    }

    @Test
    void listAllBackupJobs_pageWithAllJobsFiltered_advancesOffsetCorrectly() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1: all jobs are non-backup ("Download", "Install Software")
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":201,\"jobType\":\"Download\",\"subclient\":{\"clientId\":2}}},"
                        + "{\"jobSummary\":{\"jobId\":202,\"jobType\":\"Install Software\",\"subclient\":{\"clientId\":2}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2: offset 2 has a valid Backup job
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":203,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));

        var result = client.listAllBackupJobs(connectionId, "2", 10, 2, null);
        assertEquals(3, result.totalRecords());
        assertEquals(1, result.jobs().size(), "Only the valid backup job should be kept");
        assertEquals("203", result.jobs().get(0).jobId());
        server.verify();
    }

    @Test
    void listAllBackupJobs_middlePageError_throwsException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1 succeeds
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":5,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":301,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":302,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2 fails with 500
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withServerError());

        assertThrows(IllegalStateException.class, () -> client.listAllBackupJobs(connectionId, "2", 10, 2, null));
        server.verify();
    }

    @Test
    void listAllBackupJobs_safetyLimitExceeded_throwsException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1: totalRecords is 10
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":10,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":401,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":402,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2: hits maxPages limit of 2
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":10,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":403,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":404,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.listAllBackupJobs(connectionId, "2", 2, 2, null));
        assertTrue(ex.getMessage().contains("safety limit"));
        server.verify();
    }

    @Test
    void listAllBackupJobs_emptyPage_returnsEmptyListCleanly() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=100&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":0,\"jobs\":[]}", MediaType.APPLICATION_JSON));

        var result = client.listAllBackupJobs(connectionId, "2", 50, 100, null);
        assertEquals(0, result.totalRecords());
        assertTrue(result.jobs().isEmpty());
        server.verify();
    }

    @Test
    void listAllBackupJobs_nextPageEmptyWhileTotalRecordsRemaining_throwsIncompleteSyncException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1: 2 items, totalRecords is 5
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":5,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":501,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":502,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2: empty array while 3 records still expected
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":5,\"jobs\":[]}", MediaType.APPLICATION_JSON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.listAllBackupJobs(connectionId, "2", 10, 2, null));
        assertTrue(ex.getMessage().contains("incomplete"));
        assertTrue(ex.getMessage().contains("empty page"));
        server.verify();
    }

    @Test
    void listAllBackupJobs_nextPageMissingJobsWhileTotalRecordsRemaining_throwsIncompleteSyncException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1: 2 items, totalRecords is 5
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":5,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":503,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":504,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2: missing jobs property entirely while 3 records still expected
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":5}", MediaType.APPLICATION_JSON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.listAllBackupJobs(connectionId, "2", 10, 2, null));
        assertTrue(ex.getMessage().contains("incomplete"));
        assertTrue(ex.getMessage().contains("missing jobs"));
        server.verify();
    }

    @Test
    void listAllBackupJobs_shortPageWhileTotalRecordsRemaining_throwsIncompleteSyncException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1: 2 items, totalRecords is 5
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":5,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":505,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":506,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2: 1 item returned instead of limit 2, but total fetched is 3 < 5
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":5,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":507,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.listAllBackupJobs(connectionId, "2", 10, 2, null));
        assertTrue(ex.getMessage().contains("incomplete"));
        assertTrue(ex.getMessage().contains("short page"));
        server.verify();
    }

    @Test
    void listAllBackupJobs_totalRecordsIncreasesBetweenPages_throwsIncompleteSyncException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1: reports totalRecords = 3, returns 2 items
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":601,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":602,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2: totalRecords increased to 4 (concurrent job completed)
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":4,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":603,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":604,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.listAllBackupJobs(connectionId, "2", 10, 2, null));
        assertTrue(ex.getMessage().contains("total records changed"));
        assertTrue(ex.getMessage().contains("unstable"));
        assertTrue(ex.getMessage().contains("incomplete"));
        server.verify();
    }

    @Test
    void listAllBackupJobs_totalRecordsDecreasesBetweenPages_throwsIncompleteSyncException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Page 1: reports totalRecords = 4, returns 2 items
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":4,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":701,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":702,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Page 2: totalRecords decreased to 3 (job purged/expired)
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":703,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.listAllBackupJobs(connectionId, "2", 10, 2, null));
        assertTrue(ex.getMessage().contains("total records changed"));
        assertTrue(ex.getMessage().contains("unstable"));
        assertTrue(ex.getMessage().contains("incomplete"));
        server.verify();
    }

    @Test
    void listAllBackupJobs_jobInsertionAtTopCausesOverlapAndOmission_throwsIncompleteSyncException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        // Initial Commvault list: [Job 802, Job 801, Job 800]
        // Page 1 (offset 0, limit 2): returns [Job 802, Job 801]
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":802,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":801,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));
        // Job 803 was inserted at top: new list is [Job 803, Job 802, Job 801, Job 800]
        // Job 803 was missed because offset 0 was already processed.
        // Page 2 (offset 2, limit 2): now returns [Job 801, Job 800]. Job 801 is duplicated across pages!
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=2&offset=2"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":3,\"jobs\":["
                        + "{\"jobSummary\":{\"jobId\":801,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}},"
                        + "{\"jobSummary\":{\"jobId\":800,\"jobType\":\"Backup\",\"subclientName\":\"default\",\"subclient\":{\"clientId\":2,\"subclientId\":8}}}"
                        + "]}", MediaType.APPLICATION_JSON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.listAllBackupJobs(connectionId, "2", 10, 2, null));
        assertTrue(ex.getMessage().contains("duplicate raw job ID 801"));
        assertTrue(ex.getMessage().contains("unstable"));
        assertTrue(ex.getMessage().contains("incomplete"));
        server.verify();
    }

    @Test
    void listAllBackupJobs_firstPageEmptyWhileTotalPositive_throwsIncompleteSyncException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Job?clientId=2&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=100&offset=0"))
                .andRespond(withSuccess("{\"totalRecordsWithoutPaging\":10,\"jobs\":[]}", MediaType.APPLICATION_JSON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.listAllBackupJobs(connectionId, "2", 50, 100, null));
        assertTrue(ex.getMessage().contains("incomplete"));
        assertTrue(ex.getMessage().contains("empty page"));
        server.verify();
    }

    @Test
    void listConsoleAlerts_parsesAllFieldsCorrectly() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        String sampleJson = """
                {
                  "totalNoOfAlerts": 2,
                  "numberOfNewAlert": 2,
                  "feedsList": [
                    {
                      "liveFeedId": 9,
                      "alertName": "Data Protection Alert",
                      "alertType": "Job Management - Data Protection",
                      "alertcriteria": "Job Activity",
                      "severity": 3,
                      "status": 8,
                      "jobId": 1026,
                      "escalationLevel": 1,
                      "ntNotificationId": 90,
                      "detectedTime": {
                        "time": 1793787829,
                        "timeValue": "Wed Nov 4 17:23:30 2026"
                      },
                      "client": {
                        "clientId": 4,
                        "clientName": "zabbix-vm",
                        "displayName": "zabbix-vm-display"
                      }
                    },
                    {
                      "liveFeedId": 2,
                      "alertName": "Download Software Alert",
                      "alertType": "Software Updates - Download Software",
                      "alertcriteria": "Job Succeeded",
                      "severity": 1,
                      "status": 4,
                      "jobId": 0,
                      "detectedTime": {
                        "time": 1793613731,
                        "timeValue": "Mon Nov 2 17:01:37 2026"
                      },
                      "client": {
                        "clientId": 0
                      }
                    }
                  ]
                }
                """;
        server.expect(requestTo(ROOT + "/Alert"))
                .andExpect(header("Authtoken", "QSDK first"))
                .andRespond(withSuccess(sampleJson, MediaType.APPLICATION_JSON));

        var res = client.listConsoleAlerts(connectionId, 50);
        assertEquals(2, res.totalAlerts());
        assertEquals(2, res.newAlerts());
        assertEquals(2, res.alerts().size());

        var item1 = res.alerts().get(0);
        assertEquals("9", item1.liveFeedId());
        assertEquals("Data Protection Alert", item1.alertName());
        assertEquals("Job Management - Data Protection", item1.alertType());
        assertEquals("Job Activity", item1.alertCriteria());
        assertEquals(3, item1.severity());
        assertEquals(8, item1.status()); // Commvault 8 = unread
        assertEquals(1026L, item1.jobId());
        assertEquals("4", item1.clientId());
        assertEquals("zabbix-vm", item1.clientName());
        assertEquals("zabbix-vm-display", item1.clientDisplayName());
        assertEquals(1793787829L, item1.detectedTime().getEpochSecond());
        assertEquals("Wed Nov 4 17:23:30 2026", item1.timeValue());
        assertEquals(1, item1.escalationLevel());
        assertEquals(90L, item1.notificationId());

        var item2 = res.alerts().get(1);
        assertEquals("2", item2.liveFeedId());
        assertEquals(4, item2.status()); // Commvault 4 = read
        assertNull(item2.jobId(), "jobId <= 0 should be normalized to null");
        assertNull(item2.clientId(), "clientId 0 should be normalized to null");
        assertNull(item2.clientName());
        server.verify();
    }

    @Test
    void listConsoleAlerts_emptyResponse_returnsZeroAlerts() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Alert"))
                .andRespond(withSuccess("{\"totalNoOfAlerts\":0,\"numberOfNewAlert\":0}", MediaType.APPLICATION_JSON));

        var res = client.listConsoleAlerts(connectionId, 50);
        assertEquals(0, res.totalAlerts());
        assertEquals(0, res.newAlerts());
        assertTrue(res.alerts().isEmpty());
        server.verify();
    }

    @Test
    void listConsoleAlerts_capsAtLimit() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        String sampleJson = """
                {
                  "totalNoOfAlerts": 3,
                  "numberOfNewAlert": 3,
                  "feedsList": [
                    {"liveFeedId": 1, "alertName": "A1"},
                    {"liveFeedId": 2, "alertName": "A2"},
                    {"liveFeedId": 3, "alertName": "A3"}
                  ]
                }
                """;
        server.expect(requestTo(ROOT + "/Alert"))
                .andRespond(withSuccess(sampleJson, MediaType.APPLICATION_JSON));

        var res = client.listConsoleAlerts(connectionId, 2);
        assertEquals(3, res.totalAlerts());
        assertEquals(3, res.newAlerts());
        assertEquals(2, res.alerts().size());
        assertEquals("1", res.alerts().get(0).liveFeedId());
        assertEquals("2", res.alerts().get(1).liveFeedId());
        server.verify();
    }

    @Test
    void listConsoleAlerts_malformedResponse_throwsIllegalStateException() {
        server.expect(requestTo(ROOT + "/Login"))
                .andRespond(withSuccess("{\"token\":\"QSDK first\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ROOT + "/Alert"))
                .andRespond(withSuccess("{\"totalNoOfAlerts\":5,\"feedsList\":\"invalid\"}", MediaType.APPLICATION_JSON));

        assertThrows(IllegalStateException.class, () -> client.listConsoleAlerts(connectionId, 50));
        server.verify();
    }
}
