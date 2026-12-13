package com.kvs.crm.notification;

import com.kvs.crm.auth.service.AuthService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies SSE stream security: initial REQUEST requires a valid bearer token, while container ASYNC/ERROR
 * dispatches (which fire when an SseEmitter closes or times out after committing, when OncePerRequestFilter skips
 * re-authenticating) are permitted without throwing AccessDeniedException on an already-committed response.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class StreamControllerIT {

    @Autowired MockMvc mvc;
    @Autowired AuthService auth;

    @Test
    void initialRequestRequiresTokenWhileAsyncAndErrorDispatchesArePermitted() throws Exception {
        mvc.perform(get("/api/v1/notifications/stream"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/error"))
                .andExpect(status().isUnauthorized());

        String bearer = "Bearer " + auth.login("manager@acme.example.test", "dev-only-password").accessToken();
        MvcResult started = mvc.perform(get("/api/v1/notifications/stream").header("Authorization", bearer))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();
        assertThat(started.getResponse().getContentAsString()).contains("ready");

        // JwtAuthenticationFilter (OncePerRequestFilter) skips ASYNC/ERROR dispatches, leaving SecurityContext
        // anonymous at AuthorizationFilter; dispatcherTypeMatchers(ASYNC, ERROR).permitAll() must still allow them.
        int asyncErrorStatus = mvc.perform(get("/error")
                        .header("Authorization", bearer)
                        .with(req -> {
                            req.setDispatcherType(DispatcherType.ASYNC);
                            req.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 500);
                            return req;
                        }))
                .andReturn().getResponse().getStatus();
        assertThat(asyncErrorStatus).isEqualTo(500);

        int errorStatus = mvc.perform(get("/error")
                        .header("Authorization", bearer)
                        .with(req -> {
                            req.setDispatcherType(DispatcherType.ERROR);
                            req.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 500);
                            return req;
                        }))
                .andReturn().getResponse().getStatus();
        assertThat(errorStatus).isEqualTo(500);
    }
}
