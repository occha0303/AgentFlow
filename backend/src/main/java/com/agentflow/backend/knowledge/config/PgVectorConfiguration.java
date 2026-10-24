package com.agentflow.backend.knowledge.config;

import javax.sql.DataSource;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.TokenCountBatchingStrategy;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import com.agentflow.backend.knowledge.embedding.ValidatedEmbeddingModel;

@Configuration
public class PgVectorConfiguration {

	@Bean(name = "mysqlDataSourceProperties")
	@Primary
	@ConfigurationProperties("spring.datasource")
	DataSourceProperties mysqlDataSourceProperties() {
		return new DataSourceProperties();
	}

	@Bean(name = "dataSource")
	@Primary
	DataSource mysqlDataSource(@Qualifier("mysqlDataSourceProperties") DataSourceProperties properties) {
		return properties.initializeDataSourceBuilder().build();
	}

	@Bean(name = "ragDataSourceProperties")
	@ConfigurationProperties("rag.datasource")
	DataSourceProperties ragDataSourceProperties() {
		return new DataSourceProperties();
	}

	@Bean(name = "ragDataSource")
	DataSource ragDataSource(@Qualifier("ragDataSourceProperties") DataSourceProperties properties) {
		return properties.initializeDataSourceBuilder().build();
	}

	@Bean(name = "ragJdbcTemplate")
	JdbcTemplate ragJdbcTemplate(@Qualifier("ragDataSource") DataSource dataSource) {
		return new JdbcTemplate(dataSource);
	}

	@Bean(name = "ragTransactionTemplate")
	TransactionTemplate ragTransactionTemplate(@Qualifier("ragDataSource") DataSource dataSource) {
		// Keep this manager local: registering it as a bean would replace Boot's default MySQL manager.
		return new TransactionTemplate(new JdbcTransactionManager(dataSource));
	}

	@Bean
	BatchingStrategy knowledgeBatchingStrategy() {
		Encoding encoding = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
		var estimator = new JTokkitTokenCountEstimator(EncodingType.CL100K_BASE) {
			@Override
			public int estimate(String text) {
				return text == null ? 0 : encoding.countTokensOrdinary(text);
			}
		};
		// Retain Spring AI's default batch budget and reserve; only treat marker strings as ordinary text.
		BatchingStrategy tokenBudget = new TokenCountBatchingStrategy(estimator, 8191, 0.1,
				Document.DEFAULT_CONTENT_FORMATTER, MetadataMode.NONE);
		return documents -> tokenBudget.batch(documents).stream().flatMap(batch -> {
			var parts = new java.util.ArrayList<java.util.List<Document>>();
			for (int start = 0; start < batch.size(); start += ValidatedEmbeddingModel.MAX_INPUTS) {
				parts.add(java.util.List.copyOf(batch.subList(start,
						Math.min(start + ValidatedEmbeddingModel.MAX_INPUTS, batch.size()))));
			}
			return parts.stream();
		}).toList();
	}

	@Bean
	VectorStore knowledgeVectorStore(@Qualifier("ragJdbcTemplate") JdbcTemplate jdbcTemplate,
			EmbeddingModel embeddingModel, @Qualifier("knowledgeBatchingStrategy") BatchingStrategy batchingStrategy,
			@Value("${rag.vector.dimensions:1536}") int dimensions) {
		if (dimensions < 1 || dimensions > 2000) {
			throw new IllegalArgumentException("EMBEDDING_DIMENSIONS must be between 1 and 2000 for the HNSW vector index");
		}
		return PgVectorStore.builder(jdbcTemplate, new ValidatedEmbeddingModel(embeddingModel, dimensions))
				.dimensions(dimensions)
				.batchingStrategy(batchingStrategy)
				.initializeSchema(true)
				.build();
	}

	@Bean
	InitializingBean knowledgeVectorDimensionValidator(VectorStore knowledgeVectorStore,
			@Qualifier("ragJdbcTemplate") JdbcTemplate jdbcTemplate,
			@Value("${rag.vector.dimensions:1536}") int dimensions) {
		// Runs after the VectorStore has initialized its table; never alters existing vectors.
		return () -> {
			String columnType = jdbcTemplate.queryForObject("""
					SELECT format_type(atttypid, atttypmod) FROM pg_attribute
					WHERE attrelid = to_regclass('public.vector_store')
					AND attname = 'embedding' AND NOT attisdropped
					""", String.class);
			if (!("vector(" + dimensions + ")").equals(columnType)) {
				throw new IllegalStateException("PGVector embedding column does not match EMBEDDING_DIMENSIONS="
						+ dimensions + ". Check the existing table and model; no data was changed.");
			}
		};
	}
}
