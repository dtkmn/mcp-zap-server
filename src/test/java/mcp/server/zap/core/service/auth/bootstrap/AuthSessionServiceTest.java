package mcp.server.zap.core.service.auth.bootstrap;

import static mcp.server.zap.core.model.ScanJobType.ACTIVE_SCAN_AS_USER;
import static mcp.server.zap.core.model.ScanJobType.CLIENT_SPIDER;
import static mcp.server.zap.core.model.ScanJobType.SPIDER_SCAN_AS_USER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.configuration.AuthBootstrapProperties;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.service.ContextUserService;
import mcp.server.zap.core.service.UrlValidationService;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.protection.RequestIdentityHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class AuthSessionServiceTest {

    private static final Map<String, String> QUEUED_FORM = Map.of(
            "targetUrl", "https://shop.example.com/orders", "contextId", "1", "userId", "7");

    @TempDir
    Path tempDir;

    private ContextUserService contextUserService;
    private UrlValidationService urlValidationService;
    private AuthSessionService service;
    private EngineReportAccess identity;
    private final ReportContext origin = new ReportContext(UUID.randomUUID(), UUID.randomUUID());
    private final JdbcTemplate jdbc = new JdbcTemplate(TestPostgresJobStore.dataSource());

    @BeforeEach
    void setUp() {
        contextUserService = mock(ContextUserService.class);
        urlValidationService = mock(UrlValidationService.class);
        identity = mock(EngineReportAccess.class);
        when(identity.reportContext()).thenReturn(origin);
        service = serviceWith(
                formProfile("shop-form", "https://shop.example.com", "file:" + formPasswordFile()),
                browserProfile("shop-browser", "https://shop.example.com", "file:" + formPasswordFile()),
                headerProfile("orders-api-key", "https://api.example.com", "file:" + apiTokenFile())
        );
    }

    @Test
    void prepareAndValidateFormSessionUsesOperatorProfile() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        stubFormUser("shop-form-auth", "1", "7");
        when(contextUserService.testUserAuthentication("1", "7"))
                .thenReturn(Map.of("likelyAuthenticated", true));

        String prepareResponse = service.prepareSession("shop-form", "https://shop.example.com");

        assertThat(prepareResponse).contains(
                "Auth session prepared.",
                "Auth Profile: shop-form",
                "Auth Kind: form",
                "Authorized Origin: https://shop.example.com",
                "Context ID: 1",
                "User ID: 7",
                "Next Step: call zap_auth_session_validate"
        ).doesNotContain("example-password-value", "scan-password.txt");
        verify(urlValidationService).validateUrl("https://shop.example.com");
        verify(urlValidationService).validateUrl("https://shop.example.com/login");

        String validateResponse = service.validateSession(extractSessionId(prepareResponse));

        assertThat(validateResponse).contains(
                "Auth session validation complete.",
                "Valid: true",
                "Outcome: authenticated"
        ).doesNotContain("example-password-value", "scan-password.txt");
        verify(contextUserService).testUserAuthentication("1", "7");
        verify(contextUserService, never()).configureAutoDetectSessionManagement(anyString());
    }

    @Test
    void prepareAndValidateBrowserSessionUsesEncodedLoginPageAndKeepsSecretsOutOfResponses() throws Exception {
        Files.writeString(formPasswordFile(), "browser-password&secret", StandardCharsets.UTF_8);
        String loginUrl = "https://shop.example.com/login?next=/account&browserId=unexpected";
        AuthBootstrapProperties.Profile profile = browserProfile(
                "shop-browser", "https://shop.example.com", "file:" + formPasswordFile());
        profile.setLoginUrl(loginUrl);
        service = serviceWith(profile);
        stubFormUser("shop-browser-auth", "2", "8");
        when(contextUserService.testUserAuthentication("2", "8", "https://shop.example.com/account"))
                .thenReturn(Map.of("likelyAuthenticated", true));

        String prepareResponse = service.prepareSession("shop-browser", "https://shop.example.com/account");

        assertThat(prepareResponse).contains("Auth Kind: browser", "Provider: zap-form-login",
                "Context Name: shop-browser-auth", "Context ID: 2", "User ID: 8")
                .doesNotContain("browser-password&secret", "browser-password%26secret", "scan-password.txt");
        var ordered = inOrder(contextUserService);
        ordered.verify(contextUserService).configureContextAuthentication("2", "browserBasedAuthentication",
                "loginPageUrl=" + urlEncode(loginUrl) + "&browserId=firefox-headless",
                ".*Logout.*", ".*Sign in.*");
        ordered.verify(contextUserService).configureAutoDetectSessionManagement("2");
        ordered.verify(contextUserService).upsertUser("2", "zap-scan-user",
                "username=zap-scan-user&password=browser-password%26secret", true);
        verify(urlValidationService).validateUrl("https://shop.example.com/account");
        verify(urlValidationService).validateUrl(loginUrl);
        PreparedAuthSession session = service.getPreparedSession(extractSessionId(prepareResponse));
        assertThat(session.authKind()).isEqualTo(AuthBootstrapKind.BROWSER);
        assertThat(session.engineBound()).isTrue();

        String validateResponse = service.validateSession(session.sessionId());

        assertThat(validateResponse).contains("Auth Kind: browser", "Valid: true", "Outcome: authenticated")
                .doesNotContain("browser-password&secret", "browser-password%26secret", "scan-password.txt");
        verify(contextUserService).testUserAuthentication("2", "8", "https://shop.example.com/account");
    }

    @Test
    void browserSessionPreparationFailsBeforeUserAndSessionCreationWhenAutoDetectIsUnavailable() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        AuthBootstrapProperties.Profile profile = browserProfile(
                "shop-browser", "https://shop.example.com", "file:" + formPasswordFile());
        service = serviceWith(profile);
        stubFormUser("shop-browser-auth", "1", "7");
        ZapApiException failure = new ZapApiException("Session management unavailable", null);
        doThrow(failure).when(contextUserService).configureAutoDetectSessionManagement("1");

        assertThatThrownBy(() -> service.prepareSession("shop-browser", "https://shop.example.com/account"))
                .isSameAs(failure);

        verify(contextUserService, never()).upsertUser(anyString(), anyString(), anyString(), any());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM prepared_auth_sessions WHERE instance_id = ?",
                Integer.class, origin.instanceId())).isZero();
    }

    @Test
    void prepareHeaderSessionKeepsExistingGatewayOnlyBehavior() throws Exception {
        Files.writeString(apiTokenFile(), "api-token-value", StandardCharsets.UTF_8);

        String prepareResponse = service.prepareSession("orders-api-key", "https://api.example.com/orders");

        assertThat(prepareResponse).contains(
                "Auth Profile: orders-api-key",
                "Auth Kind: api-key",
                "Authorized Origin: https://api.example.com",
                "Engine Binding: gateway contract only",
                "Header Name: X-API-Key"
        ).doesNotContain("api-token-value", "api-token.txt");
        verify(urlValidationService).validateUrl("https://api.example.com/orders");

        String validateResponse = service.validateSession(extractSessionId(prepareResponse));
        assertThat(validateResponse).contains(
                "Valid: true",
                "Outcome: reference_valid",
                "Crawls and active scans do not send credentials from header-based sessions."
        );
        verifyNoInteractions(identity, contextUserService);
        String row = jdbc.queryForObject("""
                SELECT row_to_json(s)::text FROM prepared_auth_sessions s
                WHERE auth_session_id = ? AND instance_id IS NULL AND session_id IS NULL
                """, String.class, UUID.fromString(extractSessionId(prepareResponse)));
        assertThat(row).doesNotContain("api-token-value", "api-token.txt", "/orders", "file:");
    }

    @ParameterizedTest
    @ValueSource(strings = {"shop.example.com/page?q=private", "shop.example.com/#private",
            "user:private@shop.example.com/account", "shop.example.com/page;jsessionid=private",
            "shop.example.com/page%3Bjsessionid=private", "shop.example.com/page%3Ftoken=private",
            "shop.example.com/%xxprivate", "shop.example.com/page%253Bjsessionid=private",
            "shop.example.com/page%0Dprivate", "shop.example.com/page%5Cprivate"})
    void unsafeBrowserPagesAreRejectedBeforePreparation(String page) {
        assertThatThrownBy(() -> service.prepareSession("shop-browser", "https://" + page))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("browser verification")
                .hasMessageNotContaining("private")
                .hasNoCause();
        verifyNoInteractions(identity, contextUserService);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM prepared_auth_sessions WHERE instance_id = ?",
                Integer.class, origin.instanceId())).isZero();
    }

    @Test
    void malformedStoredBrowserPageCannotReachTheEngine() throws Exception {
        Files.writeString(formPasswordFile(), "fixture");
        stubFormUser("shop-browser-auth", "2", "8");
        String id = extractSessionId(service.prepareSession("shop-browser", "https://shop.example.com/account"));
        clearInvocations(contextUserService, identity);
        assertThat(jdbc.update("""
                UPDATE prepared_auth_sessions SET verification_path = '/page%3Bjsessionid=private'
                WHERE auth_session_id = ?
                """, UUID.fromString(id))).isOne();
        assertThatThrownBy(() -> service.validateSession(id))
                .hasMessageContaining("browser verification").hasMessageNotContaining("private");
        verifyNoInteractions(identity, contextUserService);
    }

    @Test
    void configuredProfilesRequireMigratedStorageWithAllRuntimeGrantsBeforeEngineMutation() throws Exception {
        var properties = propertiesWith(formProfile("shop-form", "https://shop.example.com", "file:" + formPasswordFile()));
        var clients = new ClientWorkspaceResolver(new ApiKeyProperties());
        try (var connection = TestPostgresJobStore.dataSource().getConnection()) {
            connection.setAutoCommit(false);
            try {
                var isolated = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                var registry = new PreparedAuthSessionRegistry(isolated, clients, properties, false, "none");
                registry.checkConfiguredStorage();
                isolated.execute("CREATE ROLE auth_session_fixture NOLOGIN");
                isolated.execute("GRANT SELECT, INSERT ON prepared_auth_sessions TO auth_session_fixture");
                isolated.execute("SET LOCAL ROLE auth_session_fixture");
                assertThatThrownBy(registry::checkConfiguredStorage).hasMessageContaining("DELETE");
                service = serviceWith(properties, isolated, false);
                assertThatThrownBy(() -> service.prepareSession("shop-form", "https://shop.example.com"))
                        .hasMessageContaining("PostgreSQL");
                verifyNoInteractions(contextUserService, identity);

                isolated.execute("RESET ROLE");
                isolated.execute("SET LOCAL search_path TO pg_catalog");
                new PreparedAuthSessionRegistry(isolated, clients, new AuthBootstrapProperties(), false, "none")
                        .checkConfiguredStorage();
                assertThatThrownBy(registry::checkConfiguredStorage).hasMessageContaining("V14");
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void changedIdentityDuringPreparationCannotProduceAnId() throws Exception {
        Files.writeString(formPasswordFile(), "fixture");
        stubFormUser("shop-form-auth", "1", "7");
        when(identity.reportContext()).thenReturn(origin, new ReportContext(origin.instanceId(), UUID.randomUUID()));

        assertThatThrownBy(() -> service.prepareSession("shop-form", "https://shop.example.com"))
                .hasMessageContaining("original ZAP session");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM prepared_auth_sessions WHERE instance_id = ?",
                Integer.class, origin.instanceId())).isZero();
    }

    @Test
    void unverifiableEngineIdentityCannotPrepareEvenOnSingleInstance() {
        when(identity.reportContext()).thenReturn(new ReportContext(null, origin.sessionId()));
        assertThatThrownBy(() -> service.prepareSession("shop-form", "https://shop.example.com"))
                .hasMessageContaining("Cannot verify the ZAP instance");
        verifyNoInteractions(contextUserService);
    }

    @Test
    void changedIdentityDuringValidationCannotReportThePreviousLoginAsValid() throws Exception {
        String id = prepareForm();
        when(contextUserService.testUserAuthentication("1", "7")).thenReturn(Map.of("likelyAuthenticated", true));
        when(identity.reportContext()).thenReturn(origin, new ReportContext(UUID.randomUUID(), origin.sessionId()));
        assertThatThrownBy(() -> service.validateSession(id)).hasMessageContaining("original ZAP session");
        verify(contextUserService).testUserAuthentication("1", "7");
    }

    @Test
    void changedWorkspaceOrMissingAuthenticatedPrincipalCannotReuseAnId() throws Exception {
        var properties = propertiesWith(formProfile("shop-form", "https://shop.example.com", "file:" + formPasswordFile()));
        service = serviceWith(properties, jdbc, true);
        assertThatThrownBy(() -> service.prepareSession("shop-form", "https://shop.example.com"))
                .hasMessageContaining("authenticated caller");
        verifyNoInteractions(identity, contextUserService);
        try {
            RequestIdentityHolder.set("caller", "one");
            String id = prepareForm();
            clearInvocations(contextUserService, identity);
            RequestIdentityHolder.set("caller", "two");
            assertThatThrownBy(() -> service.getPreparedSession(id)).hasMessageContaining("Unknown auth session ID");
            assertThatThrownBy(() -> service.validateSession(id)).hasMessageNotContaining(id);
            verifyNoInteractions(contextUserService, identity);
        } finally {
            RequestIdentityHolder.clear();
        }
    }

    @Test
    void queueLooksUpTheSubmitterOnReplayAndUsesThePersistedOwnerOnTheWorker() throws Exception {
        var properties = propertiesWith(formProfile("shop-form", "https://shop.example.com", "file:" + formPasswordFile()));
        service = serviceWith(properties, jdbc, true);
        try {
            RequestIdentityHolder.set("caller", "one");
            String id = prepareForm();
            var worker = serviceWith(properties, jdbc, true);
            when(identity.reportContext()).thenReturn(new ReportContext(origin.instanceId(), UUID.randomUUID()));
            clearInvocations(contextUserService, identity, urlValidationService);
            assertThat(worker.getQueuedSession(id).sessionId()).isEqualTo(id);
            RequestIdentityHolder.set("unrelated", "two");
            assertThatThrownBy(() -> worker.getQueuedSession(id)).hasMessageContaining("Unknown auth session");
            assertThat(worker.requireQueuedEngine(id, "caller", "one", SPIDER_SCAN_AS_USER, QUEUED_FORM))
                    .isEqualTo(origin);
            RequestIdentityHolder.clear();
            assertThat(worker.requireQueuedEngine(id, "caller", "one", ACTIVE_SCAN_AS_USER, QUEUED_FORM))
                    .isEqualTo(origin);
            assertThatThrownBy(() -> worker.requireQueuedEngine(id, "caller", "two", SPIDER_SCAN_AS_USER, QUEUED_FORM))
                    .hasMessageContaining("Unknown auth session").hasMessageNotContaining(id);
            assertThatThrownBy(() -> worker.requireQueuedEngine(id, "other", "one", SPIDER_SCAN_AS_USER, QUEUED_FORM))
                    .hasMessageContaining("Unknown auth session").hasMessageNotContaining(id);
            verifyNoInteractions(contextUserService, identity, urlValidationService);
            RequestIdentityHolder.set("caller", "one");
            assertThatThrownBy(() -> worker.getPreparedSession(id)).hasMessageContaining("original ZAP session");
        } finally {
            RequestIdentityHolder.clear();
        }
    }

    @Test
    void queueRejectsDifferentOriginKindContextOrUserEvenForTheSameOwner() throws Exception {
        String form = prepareForm();
        stubFormUser("shop-browser-auth", "1", "7");
        String browser = extractSessionId(service.prepareSession("shop-browser", "https://shop.example.com/account"));
        clearInvocations(contextUserService, identity, urlValidationService);
        String target = "https://shop.example.com/orders";
        var client = Map.of("targetUrl", target, "contextName", "shop-browser-auth", "userName", "zap-scan-user");
        assertThat(service.requireQueuedEngine(browser, "anonymous", "default-workspace", CLIENT_SPIDER, client))
                .isEqualTo(origin);
        assertThatThrownBy(() -> service.requireQueuedEngine(browser, "anonymous", "default-workspace",
                SPIDER_SCAN_AS_USER, QUEUED_FORM)).hasMessageContaining("does not match");
        for (var altered : List.of(
                Map.of("targetUrl", target, "contextName", "other", "userName", "zap-scan-user"),
                Map.of("targetUrl", target, "contextName", "shop-browser-auth", "userName", "other"))) {
            assertThatThrownBy(() -> service.requireQueuedEngine(browser, "anonymous", "default-workspace",
                    CLIENT_SPIDER, altered)).hasMessageContaining("does not match");
        }
        for (var altered : List.of(
                Map.of("targetUrl", "https://shop.example.com:8443/?private", "contextId", "1", "userId", "7"),
                Map.of("targetUrl", "https://shop.example.com/%xxprivate", "contextId", "1", "userId", "7"),
                Map.of("targetUrl", target, "contextId", "2", "userId", "7"),
                Map.of("targetUrl", target, "contextId", "1", "userId", "8"),
                Map.of("targetUrl", target, "contextId", "1", "userId", "7", "userName", "other"))) {
            assertThatThrownBy(() -> service.requireQueuedEngine(form, "anonymous", "default-workspace",
                    ACTIVE_SCAN_AS_USER, altered)).hasMessageContaining("does not match")
                    .hasMessageNotContaining("private").hasMessageNotContaining(form).hasNoCause();
        }
        verifyNoInteractions(contextUserService, identity, urlValidationService);
    }

    @Test
    void currentProfileAndUrlPolicyAreCheckedOnTheReadingReplica() throws Exception {
        String id = prepareForm();
        clearInvocations(contextUserService, identity);
        var profile = formProfile("shop-form", "https://shop.example.com", "file:" + formPasswordFile());
        profile.setUsername("different-account");
        var changedProfile = serviceWith(profile);
        assertThatThrownBy(() -> changedProfile.getPreparedSession(id)).hasMessageContaining("profile changed");
        assertThatThrownBy(() -> changedProfile.getQueuedSession(id)).hasMessageContaining("profile changed");
        assertThatThrownBy(() -> changedProfile.requireQueuedEngine(id, "anonymous", "default-workspace",
                SPIDER_SCAN_AS_USER, QUEUED_FORM)).hasMessageContaining("profile changed");
        verifyNoInteractions(contextUserService, identity);
        doThrow(new IllegalArgumentException("now disallowed")).when(urlValidationService)
                .validateUrl("https://shop.example.com/login");
        assertThatThrownBy(() -> service.validateSession(id)).hasMessage("now disallowed");
        verifyNoInteractions(contextUserService);
    }

    @Test
    void lifetimeIsConfigurableAndAuthorizedReadsNeverRenewIt() throws Exception {
        var properties = propertiesWith(formProfile("shop-form", "https://shop.example.com", "file:" + formPasswordFile()));
        assertThatThrownBy(() -> properties.setSessionTtl(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        properties.setSessionTtl(Duration.ofMinutes(7));
        service = serviceWith(properties, jdbc, false);
        String id = prepareForm();
        String times = """
                SELECT expires_at FROM prepared_auth_sessions
                WHERE auth_session_id = ? AND expires_at - prepared_at = interval '7 minutes'
                """;
        var before = jdbc.queryForObject(times, OffsetDateTime.class, UUID.fromString(id));
        assertThat(service.getPreparedSession(id).userId()).isEqualTo("7");
        when(contextUserService.testUserAuthentication("1", "7")).thenReturn(Map.of("likelyAuthenticated", true));
        assertThat(service.validateSession(id)).contains("Valid: true");
        assertThat(jdbc.queryForObject(times, OffsetDateTime.class, UUID.fromString(id))).isEqualTo(before);
    }

    @Test
    void expiredDuringValidationCannotReturnSuccessfulLogin() throws Exception {
        String id = prepareForm();
        when(contextUserService.testUserAuthentication("1", "7")).thenAnswer(invocation -> {
            assertThat(jdbc.update("""
                    UPDATE prepared_auth_sessions
                    SET prepared_at = statement_timestamp() - interval '31 minutes',
                        expires_at = statement_timestamp() - interval '1 minute'
                    WHERE auth_session_id = ?
                    """, UUID.fromString(id))).isOne();
            return Map.of("likelyAuthenticated", true);
        });
        assertThatThrownBy(() -> service.validateSession(id)).hasMessageContaining("expired");
        clearInvocations(contextUserService, identity, urlValidationService);
        assertThatThrownBy(() -> service.getQueuedSession(id)).hasMessageContaining("expired");
        assertThatThrownBy(() -> service.requireQueuedEngine(id, "anonymous", "default-workspace",
                ACTIVE_SCAN_AS_USER, QUEUED_FORM)).hasMessageContaining("expired");
        verifyNoInteractions(contextUserService, identity, urlValidationService);
    }

    @Test
    void aLostDatabaseConnectionCannotFallBackToALocallyPreparedSession() throws Exception {
        var properties = propertiesWith(formProfile("shop-form", "https://shop.example.com", "file:" + formPasswordFile()));
        try (var connection = TestPostgresJobStore.dataSource().getConnection()) {
            var isolated = new SingleConnectionDataSource(connection, true);
            service = serviceWith(properties, new JdbcTemplate(isolated), false);
            String id = prepareForm();
            clearInvocations(contextUserService, identity);
            isolated.destroy();
            assertThatThrownBy(() -> service.validateSession(id)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("PostgreSQL");
            assertThatThrownBy(() -> service.prepareSession("shop-form", "https://shop.example.com"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("PostgreSQL");
            verifyNoInteractions(contextUserService, identity);
        }
    }

    private String prepareForm() throws Exception {
        Files.writeString(formPasswordFile(), "fixture");
        stubFormUser("shop-form-auth", "1", "7");
        return extractSessionId(service.prepareSession("shop-form", "https://shop.example.com"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"shop-form", "shop-browser"})
    void loginCredentialCannotBeReboundToCallerSelectedOrigin(String profileId) {
        assertThatThrownBy(() -> service.prepareSession(profileId, "https://attacker.example"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("targetUrl origin is not authorized for auth profile");

        verify(urlValidationService).validateUrl("https://attacker.example");
        verify(urlValidationService).validateUrl("https://shop.example.com/login");
        verifyNoInteractions(contextUserService);
    }

    @Test
    void profileAllowsCallerSelectedPathOnAuthorizedOrigin() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        stubFormUser("shop-form-auth", "3", "8");

        String response = service.prepareSession("shop-form", "https://shop.example.com/admin");

        assertThat(response).contains("Target URL: https://shop.example.com/admin");
    }

    @Test
    @SuppressWarnings("unchecked")
    void sameProfileContextScopeIsImmutableAcrossCallerPaths() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        when(contextUserService.upsertContext(eq("shop-form-auth"), anyList(), anyList(), eq(true)))
                .thenReturn(Map.of("contextId", "1"));
        when(contextUserService.upsertUser(
                eq("1"),
                eq("zap-scan-user"),
                startsWith("username=zap-scan-user&password="),
                eq(true)
        )).thenReturn(Map.of("userId", "7", "userName", "zap-scan-user"));

        service.prepareSession("shop-form", "https://shop.example.com/admin");
        service.prepareSession("shop-form", "https://shop.example.com/orders");

        ArgumentCaptor<List<String>> scopes = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<String>> exclusions = ArgumentCaptor.forClass(List.class);
        verify(contextUserService, times(2)).upsertContext(
                eq("shop-form-auth"),
                scopes.capture(),
                exclusions.capture(),
                eq(true)
        );
        List<String> firstScope = scopes.getAllValues().get(0);
        List<String> secondScope = scopes.getAllValues().get(1);
        assertThat(firstScope).isEqualTo(secondScope).hasSize(1);
        assertThat(exclusions.getAllValues().get(0))
                .isEqualTo(exclusions.getAllValues().get(1))
                .hasSize(1);

        String profileScope = firstScope.getFirst();
        assertThat(Pattern.matches(profileScope, "https://shop.example.com")).isTrue();
        assertThat(Pattern.matches(profileScope, "https://shop.example.com/admin")).isTrue();
        assertThat(Pattern.matches(profileScope, "https://shop.example.com/admin/users")).isTrue();
        assertThat(Pattern.matches(profileScope, "https://shop.example.com/orders")).isTrue();
        assertThat(Pattern.matches(profileScope, "HTTPS://SHOP.EXAMPLE.COM:443/orders")).isTrue();
        assertThat(Pattern.matches(profileScope, "https://shop.example.com./orders")).isFalse();
        assertThat(Pattern.matches(profileScope, "https://shop.example.com.attacker.test/admin")).isFalse();
        assertThat(Pattern.matches(profileScope, "https://shop.example.com:8443/admin")).isFalse();
        assertThat(Pattern.matches(profileScope, "http://shop.example.com/admin")).isFalse();
    }

    @Test
    void eachProfileOwnsADistinctZapContext() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        service = serviceWith(
                formProfile("shop-a", "https://shop.example.com", "file:" + formPasswordFile()),
                formProfile("shop-b", "https://shop.example.com", "file:" + formPasswordFile())
        );
        stubFormUser("shop-a-auth", "11", "21");
        stubFormUser("shop-b-auth", "12", "22");

        String first = service.prepareSession("shop-a", "https://shop.example.com");
        String second = service.prepareSession("shop-b", "https://shop.example.com");

        assertThat(first).contains("Context Name: shop-a-auth");
        assertThat(second).contains("Context Name: shop-b-auth");
    }

    @Test
    void formLoginEncodesProfileConfigurationToBlockParameterInjection() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        String loginUrl = "https://shop.example.com/login?x=1&loginUrl=https://attacker.example/steal";
        AuthBootstrapProperties.Profile profile = formProfile(
                "shop-form",
                "https://shop.example.com",
                "file:" + formPasswordFile()
        );
        profile.setLoginUrl(loginUrl);
        profile.setUsernameField("user.name");
        profile.setPasswordField("pass-word");
        service = serviceWith(profile);
        stubFormUser("shop-form-auth", "1", "7");

        service.prepareSession("shop-form", "https://shop.example.com");

        verify(contextUserService).configureContextAuthentication(
                eq("1"),
                eq("formBasedAuthentication"),
                eq(authMethodConfig(loginUrl, "user.name", "pass-word")),
                eq(".*Logout.*"),
                eq(".*Sign in.*")
        );
    }

    @Test
    void formLoginRejectsUnsafeProfileFieldBeforeReadingSecretOrConfiguringZap() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        AuthBootstrapProperties.Profile profile = formProfile(
                "shop-form",
                "https://shop.example.com",
                "file:" + formPasswordFile()
        );
        profile.setUsernameField("username&loginUrl=https://attacker.example/steal");
        service = serviceWith(profile);

        assertThatThrownBy(() -> service.prepareSession("shop-form", "https://shop.example.com"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("usernameField contains unsupported characters");

        verifyNoInteractions(contextUserService);
    }

    @Test
    void missingProfileCredentialFailsBeforeZapMutation() {
        String envName = "MCP_ZAP_AUTH_PROFILE_TEST_MISSING";
        AuthBootstrapProperties.Profile profile = formProfile(
                "missing-env",
                "https://shop.example.com",
                "env:" + envName
        );
        service = serviceWith(profile);

        assertThatThrownBy(() -> service.prepareSession("missing-env", "https://shop.example.com"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Auth profile credential could not be resolved")
                .hasNoCause();

        verifyNoInteractions(contextUserService);
    }

    @Test
    void unreadableProfileFileFailsBeforeZapMutation() {
        AuthBootstrapProperties.Profile profile = formProfile(
                "missing-file",
                "https://shop.example.com",
                "file:" + tempDir.resolve("missing-secret")
        );
        service = serviceWith(profile);

        assertThatThrownBy(() -> service.prepareSession("missing-file", "https://shop.example.com"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Auth profile credential could not be resolved")
                .hasNoCause();

        verifyNoInteractions(contextUserService);
    }

    @Test
    void unknownProfileFailsWithoutZapMutation() {
        assertThatThrownBy(() -> service.prepareSession("missing", "https://shop.example.com"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown auth profile ID: missing");

        verifyNoInteractions(contextUserService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"shop-form", "shop-browser"})
    void failedLoginValidationReturnsFailureWithoutSecretLeakage(String profileId) throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        stubFormUser(profileId + "-auth", "1", "7");
        if (profileId.equals("shop-browser")) {
            when(contextUserService.testUserAuthentication("1", "7", "https://shop.example.com"))
                    .thenReturn(Map.of("likelyAuthenticated", false));
        } else {
            when(contextUserService.testUserAuthentication("1", "7"))
                    .thenReturn(Map.of("likelyAuthenticated", false));
        }

        String prepared = service.prepareSession(profileId, "https://shop.example.com");
        String response = service.validateSession(extractSessionId(prepared));

        assertThat(response).contains("Valid: false", "Outcome: authentication_failed")
            .doesNotContain("example-password-value", "scan-password.txt");
    }

    @Test
    void indeterminateBrowserValidationDoesNotClaimSuccessOrFailure() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        stubFormUser("shop-browser-auth", "1", "7");
        when(contextUserService.testUserAuthentication("1", "7", "https://shop.example.com"))
                .thenReturn(Map.of());

        String prepared = service.prepareSession("shop-browser", "https://shop.example.com");
        String response = service.validateSession(extractSessionId(prepared));

        assertThat(response).contains("Valid: false", "Outcome: authentication_unconfirmed",
                        "Authentication could not be confirmed", "Verify protected-page access")
                .doesNotContain("authentication_failed", "example-password-value", "scan-password.txt");
    }

    @Test
    void indeterminateFormValidationFailsClosed() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        stubFormUser("shop-form-auth", "1", "7");
        when(contextUserService.testUserAuthentication("1", "7"))
                .thenReturn(Map.of());

        String prepared = service.prepareSession("shop-form", "https://shop.example.com");
        String response = service.validateSession(extractSessionId(prepared));

        assertThat(response).contains(
                "Valid: false",
                "Outcome: authentication_failed",
                "likelyAuthenticated=null"
        )
                .doesNotContain("example-password-value", "scan-password.txt");
    }

    @Test
    void validationRejectsSessionWhoseStoredLoginEscapesProfileOrigin() throws Exception {
        Files.writeString(formPasswordFile(), "example-password-value", StandardCharsets.UTF_8);
        PreparedAuthSession session = new PreparedAuthSession(
                "tampered",
                "shop-form",
                AuthBootstrapKind.FORM,
                "zap-form-login",
                new TargetDescriptor(
                        TargetDescriptor.Kind.WEB,
                        "https://shop.example.com",
                        "shop-form-auth"
                ),
                HttpOrigin.fromConfiguredOrigin("https://shop.example.com"),
                "file:" + formPasswordFile(),
                "shop-form-auth",
                "1",
                "zap-scan-user",
                "7",
                null,
                "https://attacker.example/login",
                true
        );
        var provider = new FormLoginAuthBootstrapProvider(
                contextUserService, new CredentialReferenceResolver(), urlValidationService);

        assertThatThrownBy(() -> provider.validate(session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("auth session loginUrl origin is not authorized for auth profile");

        verifyNoInteractions(contextUserService);
    }

    private AuthSessionService serviceWith(AuthBootstrapProperties.Profile... profiles) {
        return serviceWith(propertiesWith(profiles), jdbc, false);
    }

    private AuthSessionService serviceWith(AuthBootstrapProperties properties, JdbcTemplate database, boolean secured) {
        CredentialReferenceResolver credentialResolver = new CredentialReferenceResolver();
        return new AuthSessionService(
                List.of(
                        new FormLoginAuthBootstrapProvider(contextUserService, credentialResolver, urlValidationService),
                        new HeaderCredentialAuthBootstrapProvider(credentialResolver, urlValidationService)
                ),
                new PreparedAuthSessionRegistry(database, new ClientWorkspaceResolver(new ApiKeyProperties()),
                        properties, secured, "api-key"),
                new AuthProfileResolver(properties), identity
        );
    }

    private AuthBootstrapProperties propertiesWith(AuthBootstrapProperties.Profile... profiles) {
        AuthBootstrapProperties properties = new AuthBootstrapProperties();
        properties.setProfiles(List.of(profiles));
        return properties;
    }

    private AuthBootstrapProperties.Profile formProfile(String id, String allowedOrigin, String credentialReference) {
        AuthBootstrapProperties.Profile profile = new AuthBootstrapProperties.Profile();
        profile.setId(id);
        profile.setKind("form");
        profile.setAllowedOrigin(allowedOrigin);
        profile.setCredentialReference(credentialReference);
        profile.setLoginUrl(allowedOrigin + "/login");
        profile.setUsername("zap-scan-user");
        profile.setZapUserName("zap-scan-user");
        profile.setUsernameField("username");
        profile.setPasswordField("password");
        profile.setLoggedInIndicatorRegex(".*Logout.*");
        profile.setLoggedOutIndicatorRegex(".*Sign in.*");
        return profile;
    }

    private AuthBootstrapProperties.Profile headerProfile(String id, String allowedOrigin, String credentialReference) {
        AuthBootstrapProperties.Profile profile = new AuthBootstrapProperties.Profile();
        profile.setId(id);
        profile.setKind("api-key");
        profile.setAllowedOrigin(allowedOrigin);
        profile.setCredentialReference(credentialReference);
        return profile;
    }

    private AuthBootstrapProperties.Profile browserProfile(String id, String allowedOrigin, String credentialReference) {
        AuthBootstrapProperties.Profile profile = formProfile(id, allowedOrigin, credentialReference);
        profile.setKind("browser");
        profile.setUsernameField(null);
        profile.setPasswordField(null);
        return profile;
    }

    private void stubFormUser(String contextName, String contextId, String userId) {
        when(contextUserService.upsertContext(
                eq(contextName),
                anyList(),
                anyList(),
                eq(true)
        )).thenReturn(Map.of("contextId", contextId));
        when(contextUserService.configureContextAuthentication(
                eq(contextId),
                eq("formBasedAuthentication"),
                eq(authMethodConfig("https://shop.example.com/login", "username", "password")),
                eq(".*Logout.*"),
                eq(".*Sign in.*")
        )).thenReturn(Map.of("contextId", contextId));
        when(contextUserService.upsertUser(
                eq(contextId),
                eq("zap-scan-user"),
                startsWith("username=zap-scan-user&password="),
                eq(true)
        )).thenReturn(Map.of("userId", userId, "userName", "zap-scan-user"));
    }

    private String extractSessionId(String response) {
        for (String line : response.split("\\R")) {
            if (line.startsWith("Session ID: ")) {
                return line.substring("Session ID: ".length()).trim();
            }
        }
        throw new AssertionError("No session ID found in response: " + response);
    }

    private String authMethodConfig(String loginUrl, String usernameField, String passwordField) {
        String loginRequestData = usernameField + "={%username%}&" + passwordField + "={%password%}";
        return "loginUrl=" + urlEncode(loginUrl) + "&loginRequestData=" + urlEncode(loginRequestData);
    }

    private String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Path formPasswordFile() {
        return tempDir.resolve("scan-password.txt");
    }

    private Path apiTokenFile() {
        return tempDir.resolve("api-token.txt");
    }

}
