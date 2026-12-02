package com.mspportal.application;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;

/**
 * The browser asks before every non-simple call (preflight). Every method the frontend uses must be allowed for its
 * origin, or the call never leaves the browser: PATCH was missing, so acknowledging an alert, changing a ticket's
 * status or editing a site or device failed for everyone with a network error.
 */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CorsPreflightTest {

    @Autowired MockMvc mockMvc;

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE"})
    void theFrontendMayUseEveryMethodItCalls(String method) throws Exception {
        MvcResult r = mockMvc.perform(options("/api/v1/monitoring/alerts/00000000-0000-0000-0000-000000000001/acknowledge")
                .header("Origin", "http://localhost:5173")
                .header("Access-Control-Request-Method", method)
                .header("Access-Control-Request-Headers", "authorization,content-type")).andReturn();

        assertEquals(200, r.getResponse().getStatus(), method + " preflight");
        assertEquals("http://localhost:5173", r.getResponse().getHeader("Access-Control-Allow-Origin"));
    }
}
