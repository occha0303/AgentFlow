package com.agentflow.backend.knowledge.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.knowledge.embedding.ValidatedEmbeddingModel;
import com.agentflow.backend.knowledge.service.KnowledgeIngestionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.*;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Real PgVectorStore algorithms, Fake model and Mock JDBC/transactions; never opens a DB connection. */
class ValidatedEmbeddingStoreTests {

	@Test void normal1536AndMoreThanTenInputsReachJdbcOnlyAfterAllVectorsValidate() {
		var fixture = new Fixture();
		fixture.store.add(IntStream.range(0, 23).mapToObj(i -> new Document("fact " + i)).toList());
		assertEquals(List.of(10, 10, 3), fixture.batchSizes);
		verify(fixture.jdbc, atLeastOnce()).batchUpdate(anyString(), any(org.springframework.jdbc.core.BatchPreparedStatementSetter.class));
	}

	@ParameterizedTest @ValueSource(strings = {"dimensions", "count", "index", "nonfinite", "second-batch"})
	void invalidOrFailedEmbeddingBatchNeverProducesJdbcWrites(String failure) {
		var fixture = new Fixture(); fixture.failure = failure;
		assertThrows(RuntimeException.class, () -> fixture.store.add(IntStream.range(0, 23)
				.mapToObj(i -> new Document("fact " + i)).toList()));
		verifyNoInteractions(fixture.jdbc);
		if (failure.equals("second-batch")) assertEquals(List.of(10, 10), fixture.batchSizes);
	}

	@ParameterizedTest @ValueSource(strings = {"dimensions", "count", "second-batch"})
	void ingestionRollsBackAndDoesNotCommitForInvalidVectorsOrMiddleBatchFailure(String failure) {
		var fixture = new Fixture(); fixture.failure = failure;
		var transactionManager = mock(PlatformTransactionManager.class);
		var status = new SimpleTransactionStatus(); when(transactionManager.getTransaction(any())).thenReturn(status);
		var service = new KnowledgeIngestionService(fixture.store, mock(AiConfigurationGuard.class), new TransactionTemplate(transactionManager));
		var file = new MockMultipartFile("file", "QA-CIP-482.txt", "text/plain", "a ".repeat(18000).getBytes(StandardCharsets.UTF_8));
		assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.ingest(file)).getStatusCode().value());
		verify(transactionManager).rollback(status); verify(transactionManager, never()).commit(any());
		verifyNoInteractions(fixture.jdbc);
	}

	@Test void directOversizedBatchIsRejectedBeforeCallingTheModel() {
		var model = mock(EmbeddingModel.class);
		assertThrows(IllegalArgumentException.class, () -> new ValidatedEmbeddingModel(model, 1536)
				.embed(IntStream.range(0, 11).mapToObj(i -> "x").toList()));
		verifyNoInteractions(model);
	}

	private static class Fixture {
		final JdbcTemplate jdbc = mock(JdbcTemplate.class);
		final List<Integer> batchSizes = new ArrayList<>();
		final AtomicInteger batches = new AtomicInteger();
		String failure = "";
		final EmbeddingModel model = new EmbeddingModel() {
			@Override public EmbeddingResponse call(EmbeddingRequest request) {
				batchSizes.add(request.getInstructions().size()); int batch = batches.incrementAndGet();
				if (failure.equals("second-batch") && batch == 2) throw new IllegalStateException("Fake provider failed");
				int count = request.getInstructions().size() - (failure.equals("count") ? 1 : 0);
				var result = new ArrayList<Embedding>();
				for (int i = 0; i < count; i++) {
					float[] vector = new float[failure.equals("dimensions") ? 1024 : 1536];
					if (failure.equals("nonfinite")) vector[0] = Float.NaN;
					result.add(new Embedding(vector, failure.equals("index") ? 0 : i));
				}
				return new EmbeddingResponse(result);
			}
			@Override public float[] embed(Document document) { return embed(document.getText()); }
		};
		final PgVectorStore store = PgVectorStore.builder(jdbc, new ValidatedEmbeddingModel(model, 1536))
				.dimensions(1536).initializeSchema(false).batchingStrategy(new PgVectorConfiguration().knowledgeBatchingStrategy()).build();
	}
}
