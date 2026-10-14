package com.agentflow.backend.qa;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/** Test-only gate: JUnit evaluates this before Spring's context lifecycle callbacks. */
public class IsolatedIntegrationEnvironment implements ExecutionCondition {

	static final String PROFILE = "isolated-integration";
	static final String ENABLE = "AGENTFLOW_INTEGRATION_TESTS";
	static final String PROPERTY_SOURCE = "agentflow-isolated-integration";

	protected Map<String, String> variables() { return System.getenv(); }

	@Override
	public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
		Map<String, String> values = variables();
		String enabled = values.getOrDefault(ENABLE, "false");
		if (enabled.equalsIgnoreCase("false") || enabled.isBlank()) {
			return ConditionEvaluationResult.disabled("Full-context QA is NOT RUN: explicit opt-in and dedicated QA resources required");
		}
		try {
			properties(values); // No Spring context, network connection, .env read or resource creation.
			return ConditionEvaluationResult.enabled("Dedicated QA resource settings validated before Spring startup");
		} catch (IllegalStateException exception) {
			throw new ExtensionConfigurationException(exception.getMessage()); // Never expose supplied values.
		}
	}

	static Map<String, Object> properties(Map<String, String> values) {
		if (!"true".equalsIgnoreCase(values.get(ENABLE))) throw unsafe(ENABLE);
		String namespace = required(values, "AGENTFLOW_TEST_NAMESPACE");
		if (!namespace.matches("[a-z][a-z0-9_]{7,19}")) throw unsafe("AGENTFLOW_TEST_NAMESPACE");
		String mysql = jdbc(values, "AGENTFLOW_TEST_MYSQL_URL", "mysql", "agentflow_qa_" + namespace);
		String postgres = jdbc(values, "AGENTFLOW_TEST_PGVECTOR_URL", "postgresql", "agentflow_rag_qa_" + namespace);
		String mysqlUser = qaUser(values, "AGENTFLOW_TEST_MYSQL_USERNAME");
		String postgresUser = qaUser(values, "AGENTFLOW_TEST_PGVECTOR_USERNAME");
		String redisHost = required(values, "AGENTFLOW_TEST_REDIS_HOST");
		if (!loopback(redisHost)) throw unsafe("AGENTFLOW_TEST_REDIS_HOST");
		int redisPort = integer(values, "AGENTFLOW_TEST_REDIS_PORT", 1, 65535);
		int redisDatabase = integer(values, "AGENTFLOW_TEST_REDIS_DATABASE", 1, 15);
		String nameserver = required(values, "AGENTFLOW_TEST_MQ_NAMESERVER");
		URI mq = uri("tcp://" + nameserver, "AGENTFLOW_TEST_MQ_NAMESERVER");
		if (!loopback(mq.getHost()) || mq.getPort() < 1 || mq.getPort() > 65535
				|| mq.getRawUserInfo() != null || !"".equals(mq.getRawPath())
				|| mq.getRawQuery() != null || mq.getRawFragment() != null) throw unsafe("AGENTFLOW_TEST_MQ_NAMESERVER");

		Map<String, Object> properties = new LinkedHashMap<>();
		properties.put("spring.config.import", "");
		properties.put("server.port", "0");
		properties.put("spring.datasource.url", mysql);
		properties.put("spring.datasource.username", mysqlUser);
		properties.put("spring.datasource.password", required(values, "AGENTFLOW_TEST_MYSQL_PASSWORD"));
		properties.put("spring.datasource.driver-class-name", "com.mysql.cj.jdbc.Driver");
		properties.put("rag.datasource.url", postgres);
		properties.put("rag.datasource.username", postgresUser);
		properties.put("rag.datasource.password", required(values, "AGENTFLOW_TEST_PGVECTOR_PASSWORD"));
		properties.put("rag.datasource.driver-class-name", "org.postgresql.Driver");
		properties.put("rag.vector.dimensions", "1536");
		properties.put("spring.data.redis.url", ""); // A URL must not override the validated host/database.
		properties.put("spring.data.redis.host", redisHost);
		properties.put("spring.data.redis.port", redisPort);
		properties.put("spring.data.redis.database", redisDatabase);
		properties.put("spring.data.redis.username", "");
		properties.put("spring.data.redis.password", values.getOrDefault("AGENTFLOW_TEST_REDIS_PASSWORD", ""));
		properties.put("agent.run.lock-key-prefix", "agentflow:qa:" + namespace + ":run:lock:");
		properties.put("agent.run.lock-ttl-seconds", "900");
		properties.put("agent.run.stale-seconds", "600");
		properties.put("rocketmq.name-server", nameserver);
		properties.put("rocketmq.producer.group", "agentflow-qa-producer-" + namespace);
		properties.put("agent.run.mq.topic", "agentflow-qa-run-" + namespace);
		properties.put("agent.run.mq.consumer-group", "agentflow-qa-consumer-" + namespace);
		// Model beans are mocked in this suite; never inherit real provider credentials/endpoints.
		properties.put("spring.ai.openai.api-key", "test-only-not-a-credential");
		properties.put("spring.ai.openai.base-url", "http://127.0.0.1:1");
		for (String model : new String[] { "chat", "embedding" }) {
			properties.put("spring.ai.openai." + model + ".api-key", "test-only-not-a-credential");
			properties.put("spring.ai.openai." + model + ".base-url", "http://127.0.0.1:1");
			properties.put("spring.ai.openai." + model + ".model", "test-only-mock");
		}
		properties.put("search.api.key", "");
		properties.put("search.api.base-url", "http://127.0.0.1:1");
		return properties;
	}

	private static String jdbc(Map<String, String> values, String key, String scheme, String database) {
		String value = required(values, key);
		if (!value.startsWith("jdbc:")) throw unsafe(key);
		URI uri = uri(value.substring(5), key);
		// Deliberately support only simple local, dedicated database URLs. No routing/query overrides.
		if (!scheme.equals(uri.getScheme()) || !loopback(uri.getHost())
				|| !("/" + database).equals(uri.getRawPath()) || uri.getRawUserInfo() != null
				|| uri.getRawQuery() != null || uri.getRawFragment() != null
				|| uri.getPort() < 1 || uri.getPort() > 65535) throw unsafe(key);
		return value;
	}

	private static URI uri(String value, String key) {
		try { return URI.create(value); }
		catch (IllegalArgumentException exception) { throw unsafe(key); }
	}

	private static String qaUser(Map<String, String> values, String key) {
		String value = required(values, key);
		if (!value.matches("agentflow_qa(?:_[a-z0-9_]{1,18})?")) throw unsafe(key);
		return value;
	}

	private static boolean loopback(String host) {
		return host != null && Set.of("127.0.0.1", "localhost", "::1", "[::1]").contains(host.toLowerCase(java.util.Locale.ROOT));
	}

	private static int integer(Map<String, String> values, String key, int min, int max) {
		try {
			int value = Integer.parseInt(required(values, key));
			if (value < min || value > max) throw unsafe(key);
			return value;
		} catch (NumberFormatException exception) { throw unsafe(key); }
	}

	private static String required(Map<String, String> values, String key) {
		String value = values.get(key);
		if (value == null || value.isBlank()) throw unsafe(key);
		return value;
	}

	private static IllegalStateException unsafe(String key) {
		return new IllegalStateException("Unsafe or missing isolated integration setting: " + key);
	}

	/** Second boundary: pin validated targets above inherited/system properties before bean refresh. */
	public static class Initializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
		protected Map<String, String> variables() { return System.getenv(); }

		@Override
		public void initialize(ConfigurableApplicationContext context) {
			Map<String, Object> settings = properties(variables());
			if (!Set.of(context.getEnvironment().getActiveProfiles()).equals(Set.of(PROFILE))) {
				throw unsafe("active profiles (isolated-integration only)");
			}
			for (String key : new String[] { "spring.data.redis.cluster.nodes", "spring.data.redis.sentinel.master",
					"spring.data.redis.sentinel.nodes" }) {
				String value = context.getEnvironment().getProperty(key);
				if (value != null && !value.isBlank()) throw unsafe(key);
			}
			context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE, settings));
		}
	}
}
