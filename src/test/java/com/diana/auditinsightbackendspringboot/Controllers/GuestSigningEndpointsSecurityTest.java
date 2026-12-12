package com.diana.auditinsightbackendspringboot.Controllers;

import com.diana.auditinsightbackendspringboot.Services.EmailService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Guest signing links are opened by people with no account, so their endpoints must work without login, while
 * managing signature requests stays login-only. Runs against the real security filter chain.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GuestSigningEndpointsSecurityTest {

    // Own H2 instance — see AdminEndpointsSecurityTest for why the shared "testdb" can't be reused.
    @DynamicPropertySource
    static void overrideDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url",
                () -> "r2dbc:h2:mem:///guest-signing-security-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_UPPER=FALSE");
    }

    @LocalServerPort
    private int port;

    @MockitoBean
    private EmailService emailService;

    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
    }

    @Test
    void guestLink_withoutLogin_isReachableAndRejectsABadToken() {
        webTestClient.get().uri("/api/public/guest-signing/not-a-real-token")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").value(m -> org.junit.jupiter.api.Assertions.assertTrue(
                        String.valueOf(m).contains("not valid")));

        webTestClient.post().uri("/api/public/guest-signing/not-a-real-token/verification-code")
                .exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    void cancellingARequest_withoutLogin_isUnauthorized() {
        webTestClient.post().uri("/api/signature-requests/00000000-0000-0000-0000-000000000000/cancel")
                .exchange()
                .expectStatus().isUnauthorized();
    }
}
