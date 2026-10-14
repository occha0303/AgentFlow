package com.agentflow.backend.qa;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherConfig;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import com.agentflow.backend.run.service.QueuedRunDispatchScheduler;
import com.agentflow.backend.run.service.RunRecoveryScheduler;

class IsolatedIntegrationEnvironmentTests {

	@Test
	void defaultOptOutIsEvaluatedBeforeSpringCanInitializeAContext() {
		Tripwire.started.set(0);
		TestExecutionSummary summary = launch(DisabledProbe.class);
		assertEquals(0, Tripwire.started.get());
		assertEquals(0, summary.getTestsSucceededCount());
		assertTrue(summary.getContainersSkippedCount() > 0);
		assertEquals(0, summary.getTotalFailureCount());
	}

	@Test
	void unsafeOptInIsRejectedBeforeSpringCanInitializeAContext() {
		Tripwire.started.set(0);
		TestExecutionSummary summary = launch(UnsafeProbe.class);
		assertEquals(0, Tripwire.started.get());
		assertEquals(0, summary.getTestsSucceededCount());
		assertTrue(summary.getTotalFailureCount() > 0);
		assertTrue(summary.getFailures().stream().anyMatch(failure ->
				failure.getException().getMessage().contains("AGENTFLOW_TEST_NAMESPACE")));
	}

	@Test
	void positiveControlProvesTheSpringTripwireActuallyInitializesWithoutTheGate() {
		Tripwire.started.set(0);
		TestExecutionSummary summary = launch(UngatedProbe.class);
		assertEquals(1, Tripwire.started.get());
		assertEquals(1, summary.getTestsSucceededCount());
		assertEquals(0, summary.getTotalFailureCount());
	}

	@Test
	void validatedTargetsUseDedicatedDatabasesMqGroupsAndRedisNamespace() {
		Map<String, Object> settings = IsolatedIntegrationEnvironment.properties(valid());
		assertEquals("jdbc:mysql://127.0.0.1:3306/agentflow_qa_qa_oct14", settings.get("spring.datasource.url"));
		assertEquals("jdbc:postgresql://127.0.0.1:5432/agentflow_rag_qa_qa_oct14", settings.get("rag.datasource.url"));
		assertEquals("agentflow-qa-run-qa_oct14", settings.get("agent.run.mq.topic"));
		assertEquals("agentflow-qa-consumer-qa_oct14", settings.get("agent.run.mq.consumer-group"));
		assertEquals("agentflow-qa-producer-qa_oct14", settings.get("rocketmq.producer.group"));
		assertEquals(9, settings.get("spring.data.redis.database"));
		assertEquals("agentflow:qa:qa_oct14:run:lock:", settings.get("agent.run.lock-key-prefix"));
		assertEquals("", settings.get("spring.config.import"));
		assertEquals("test-only-not-a-credential", settings.get("spring.ai.openai.api-key"));
		assertEquals("http://127.0.0.1:1", settings.get("spring.ai.openai.embedding.base-url"));
		assertEquals("", settings.get("search.api.key"));
	}

	@Test
	void everyRequiredVariableMustBeExplicitRatherThanFallBackToBusinessSettings() {
		for (String key : valid().keySet()) {
			Map<String, String> variables = valid();
			variables.remove(key);
			assertThrows(IllegalStateException.class, () -> IsolatedIntegrationEnvironment.properties(variables), key);
		}
	}

	@Test
	void businessDatabasesUsersAndRedisDatabaseZeroAreRejected() {
		reject("AGENTFLOW_TEST_MYSQL_URL", "jdbc:mysql://127.0.0.1:3306/agentflow");
		reject("AGENTFLOW_TEST_PGVECTOR_URL", "jdbc:postgresql://127.0.0.1:5432/agentflow_rag");
		reject("AGENTFLOW_TEST_MYSQL_USERNAME", "agentflow");
		reject("AGENTFLOW_TEST_PGVECTOR_USERNAME", "postgres");
		reject("AGENTFLOW_TEST_REDIS_DATABASE", "0");
		reject("AGENTFLOW_TEST_REDIS_DATABASE", "16");
		reject("AGENTFLOW_TEST_NAMESPACE", "shared");
	}

	@Test
	void alternateRoutingCredentialsAndMalformedUrisNeverExposeTheirValues() {
		reject("AGENTFLOW_TEST_MYSQL_URL", "jdbc:mysql://qa:dummy-secret@127.0.0.1:3306/agentflow_qa_qa_oct14");
		reject("AGENTFLOW_TEST_MYSQL_URL", "jdbc:mysql://127.0.0.1:3306/agentflow_qa_qa_oct14?database=agentflow");
		reject("AGENTFLOW_TEST_MYSQL_URL", "jdbc:mysql://remote.example:3306/agentflow_qa_qa_oct14");
		reject("AGENTFLOW_TEST_PGVECTOR_URL", "jdbc:postgresql://127.0.0.1:5432/agentflow_rag_qa_qa_oct14#agentflow_rag");
		reject("AGENTFLOW_TEST_MQ_NAMESERVER", "127.0.0.1:9876;remote.example:9876");
		reject("AGENTFLOW_TEST_MQ_NAMESERVER", "dummy-secret@127.0.0.1:9876");
		reject("AGENTFLOW_TEST_REDIS_HOST", "remote.example");
		reject("AGENTFLOW_TEST_MYSQL_URL", "not a URI with dummy-secret");
		var gate = new IsolatedIntegrationEnvironment() {
			@Override protected Map<String, String> variables() {
				var values = valid();
				values.put("AGENTFLOW_TEST_MYSQL_URL", "dummy-secret");
				return values;
			}
		};
		var error = assertThrows(ExtensionConfigurationException.class, () -> gate.evaluateExecutionCondition(null));
		assertFalse(error.getMessage().contains("dummy-secret"));
		assertNull(error.getCause());
	}

	@Test
	void initializerPinsValidatedTargetsAboveInheritedBusinessPropertiesBeforeRefresh() {
		try (var context = new GenericApplicationContext()) {
			context.getEnvironment().setActiveProfiles("isolated-integration");
			context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("inherited",
					Map.of("spring.datasource.url", "jdbc:mysql://localhost:3306/agentflow",
							"spring.data.redis.url", "redis://localhost:6379/0",
							"agent.run.mq.topic", "agent-run-execution")));
			initializer().initialize(context);
			assertFalse(context.isActive());
			assertTrue(context.getEnvironment().getProperty("spring.datasource.url").endsWith("/agentflow_qa_qa_oct14"));
			assertEquals("", context.getEnvironment().getProperty("spring.data.redis.url"));
			assertEquals("agentflow-qa-run-qa_oct14", context.getEnvironment().getProperty("agent.run.mq.topic"));
		}
	}

	@Test
	void initializerRejectsExtraProfilesAndInheritedRedisClusterOrSentinelRouting() {
		try (var context = new GenericApplicationContext()) {
			context.getEnvironment().setActiveProfiles("isolated-integration", "production");
			assertThrows(IllegalStateException.class, () -> initializer().initialize(context));
		}
		for (String key : new String[] { "spring.data.redis.cluster.nodes", "spring.data.redis.sentinel.nodes",
				"spring.data.redis.sentinel.master" }) {
			try (var context = new GenericApplicationContext()) {
				context.getEnvironment().setActiveProfiles("isolated-integration");
				context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("inherited", Map.of(key, "business")));
				assertThrows(IllegalStateException.class, () -> initializer().initialize(context));
			}
		}
	}

	@Test
	void actualFullContextSuiteHasGateNoEnvImportAndNoBackgroundRecoveryOrDispatch() throws Exception {
		Class<?> suite = Class.forName("com.agentflow.backend.AgentflowBackendApplicationTests", false,
				getClass().getClassLoader()); // Reflection only; never launch the business Spring context.
		assertArrayEquals(new Class<?>[] { IsolatedIntegrationEnvironment.class }, suite.getAnnotation(ExtendWith.class).value());
		assertArrayEquals(new String[] { "isolated-integration" }, suite.getAnnotation(ActiveProfiles.class).value());
		assertArrayEquals(new Class<?>[] { IsolatedIntegrationEnvironment.Initializer.class },
				suite.getAnnotation(ContextConfiguration.class).initializers());
		assertArrayEquals(new String[] { "spring.config.import=" }, suite.getAnnotation(SpringBootTest.class).properties());
		assertMocked(suite, "scheduledRecovery", RunRecoveryScheduler.class);
		assertMocked(suite, "scheduledQueuedDispatcher", QueuedRunDispatchScheduler.class);
		assertMocked(suite, "chatModel", org.springframework.ai.chat.model.ChatModel.class);
		assertMocked(suite, "embeddingModel", org.springframework.ai.embedding.EmbeddingModel.class);
	}

	private static void assertMocked(Class<?> suite, String field, Class<?> type) throws Exception {
		assertEquals(type, suite.getDeclaredField(field).getType());
		assertNotNull(suite.getDeclaredField(field).getAnnotation(MockitoBean.class));
	}

	private static void reject(String key, String value) {
		Map<String, String> variables = valid();
		variables.put(key, value);
		var error = assertThrows(IllegalStateException.class, () -> IsolatedIntegrationEnvironment.properties(variables));
		assertEquals("Unsafe or missing isolated integration setting: " + key, error.getMessage());
		assertNull(error.getCause());
	}

	private static IsolatedIntegrationEnvironment.Initializer initializer() {
		return new IsolatedIntegrationEnvironment.Initializer() {
			@Override protected Map<String, String> variables() { return valid(); }
		};
	}

	private static Map<String, String> valid() {
		return new HashMap<>(Map.ofEntries(
				Map.entry("AGENTFLOW_INTEGRATION_TESTS", "true"), Map.entry("AGENTFLOW_TEST_NAMESPACE", "qa_oct14"),
				Map.entry("AGENTFLOW_TEST_MYSQL_URL", "jdbc:mysql://127.0.0.1:3306/agentflow_qa_qa_oct14"),
				Map.entry("AGENTFLOW_TEST_MYSQL_USERNAME", "agentflow_qa"), Map.entry("AGENTFLOW_TEST_MYSQL_PASSWORD", "dummy-only"),
				Map.entry("AGENTFLOW_TEST_PGVECTOR_URL", "jdbc:postgresql://127.0.0.1:5432/agentflow_rag_qa_qa_oct14"),
				Map.entry("AGENTFLOW_TEST_PGVECTOR_USERNAME", "agentflow_qa"), Map.entry("AGENTFLOW_TEST_PGVECTOR_PASSWORD", "dummy-only"),
				Map.entry("AGENTFLOW_TEST_REDIS_HOST", "127.0.0.1"), Map.entry("AGENTFLOW_TEST_REDIS_PORT", "6379"),
				Map.entry("AGENTFLOW_TEST_REDIS_DATABASE", "9"), Map.entry("AGENTFLOW_TEST_MQ_NAMESERVER", "127.0.0.1:9876")));
	}

	private static TestExecutionSummary launch(Class<?> probe) {
		var listener = new SummaryGeneratingListener();
		var request = LauncherDiscoveryRequestBuilder.request().selectors(selectClass(probe))
				.configurationParameter("agentflow.qa.probe", "true").build();
		// Probe failures are assertions of this test, not separate Surefire failures.
		var config = LauncherConfig.builder().enableTestExecutionListenerAutoRegistration(false).build();
		LauncherFactory.create(config).execute(request, listener);
		return listener.getSummary();
	}

	public static class DisabledGate extends IsolatedIntegrationEnvironment {
		@Override protected Map<String, String> variables() { return Map.of(); }
	}

	public static class UnsafeGate extends IsolatedIntegrationEnvironment {
		@Override protected Map<String, String> variables() { return Map.of(ENABLE, "true"); }
	}

	public static class Tripwire implements ApplicationContextInitializer<ConfigurableApplicationContext> {
		static final AtomicInteger started = new AtomicInteger();
		@Override public void initialize(ConfigurableApplicationContext context) { started.incrementAndGet(); }
	}

	// Even broad IDE/Maven discovery must not independently execute deliberately invalid probes.
	public static class ProbeSelectionGate implements ExecutionCondition {
		@Override public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
			return context.getConfigurationParameter("agentflow.qa.probe").filter("true"::equals).isPresent()
					? ConditionEvaluationResult.enabled("Launched by the asserting regression test")
					: ConditionEvaluationResult.disabled("Launcher-only fixture, not an independent test");
		}
	}

	@ExtendWith({ ProbeSelectionGate.class, DisabledGate.class, SpringExtension.class })
	@ContextConfiguration(classes = EmptyConfig.class, initializers = Tripwire.class)
	static class DisabledProbe { @Test void mustNotExecute() { fail("Gate was bypassed"); } }

	@ExtendWith({ ProbeSelectionGate.class, UnsafeGate.class, SpringExtension.class })
	@ContextConfiguration(classes = EmptyConfig.class, initializers = Tripwire.class)
	static class UnsafeProbe { @Test void mustNotExecute() { fail("Gate was bypassed"); } }

	@ExtendWith({ ProbeSelectionGate.class, SpringExtension.class })
	@ContextConfiguration(classes = EmptyConfig.class, initializers = Tripwire.class)
	@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
	static class UngatedProbe { @Test void executes() { assertEquals(1, Tripwire.started.get()); } }

	// No component scan, auto-configuration, datasource or network clients in the tripwire context.
	static class EmptyConfig { }
}
