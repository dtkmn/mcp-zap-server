package mcp.server.zap.core.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class OperationIdsTest {
    private static final String SIGNER = "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET";
    private static final String JWT = "JWT_SECRET";
    private static final String REQUIRE = "--mcp.server.guided.require-persistent-signing=true";
    private final ClientWorkspaceResolver clients = new ClientWorkspaceResolver(new ApiKeyProperties());

    private ApplicationContextRunner runner(Map<String, Object> env, String... args) {
        return new ApplicationContextRunner()
                .withInitializer(context -> {
                    var sources = context.getEnvironment().getPropertySources();
                    sources.replace("systemEnvironment", new SystemEnvironmentPropertySource("systemEnvironment", env));
                    sources.addFirst(new SimpleCommandLinePropertySource(args));
                    context.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor());
                })
                .withBean(ClientWorkspaceResolver.class, () -> clients)
                .withUserConfiguration(OperationIds.class);
    }

    @Test
    void helmRejectsMissingKeyAtStartupEvenWithLazyInitialization() {
        runner(Map.of(), REQUIRE).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining(SIGNER);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "\u2003", "your-secure-operation-signing-secret-here", "__REPLACE_JWT_SECRET__"})
    void explicitInvalidKeyNeverSilentlySwitchesToJwt(String value) {
        runner(Map.of(SIGNER, value, JWT, "existing-private-jwt"), REQUIRE).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining(SIGNER)
                    .hasMessageNotContaining("existing-private-jwt")
                    .hasMessageNotContaining("your-secure-")
                    .hasMessageNotContaining("__REPLACE_");
        });
    }

    @Test
    void helmRejectsPlaceholderJwtFallback() {
        runner(Map.of(JWT, "your-secure-jwt-secret-here"), REQUIRE).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining(SIGNER);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {SIGNER, JWT})
    void acceptsExistingIdsWithTheOriginalKeyAndPrecedence(String source) {
        String key = "existing-signing-key";
        var previous = new OperationIds(clients, key);
        String original = previous.encode("crawl", "queue", "http", "job-7", previous.currentOwner());
        Map<String, Object> env = source.equals(SIGNER)
                ? Map.of(SIGNER, " " + key + " ", JWT, "different-jwt-key")
                : Map.of(JWT, key);
        runner(env, REQUIRE).run(context -> {
            var current = context.getBean(OperationIds.class);
            assertThat(current.verify(original)).isEqualTo(previous.verify(original));
        });
    }

    @Test
    void standaloneDefaultKeepsUsingTheProcessKey() {
        var prior = new OperationIds(clients, "");
        String original = prior.encode("crawl", "queue", "http", "job-7", prior.currentOwner());
        runner(Map.of()).run(context ->
                assertThat(context.getBean(OperationIds.class).verify(original)).isEqualTo(prior.verify(original)));
    }
}
