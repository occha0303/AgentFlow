package com.agentflow.backend.knowledge.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.charset.StandardCharsets;
import com.agentflow.backend.ai.qa.RagQaBudget;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class RagQaIngestionTests {

	@Test void smallSingleChunkUploadCommitsAndCannotBeRepeatedInTheSession() {
		var fixture = new Fixture();
		var result = fixture.service.ingest(file("CIP-482 retention is 17 days."));
		assertEquals(1, result.chunkCount());
		verify(fixture.store).add(argThat(chunks -> chunks.size() == 1
				&& "QA-CIP-482.txt".equals(chunks.getFirst().getMetadata().get("sourceFileName"))
				&& chunks.getFirst().getMetadata().get("documentId") != null));
		verify(fixture.tx).commit(fixture.status);
		assertThrows(IllegalStateException.class, () -> fixture.service.ingest(file("second")));
		verify(fixture.store, times(1)).add(anyList());
	}

	@Test void qaFileLimitIsEnforcedBeforeParsingOrStartingATransaction() throws Exception {
		var fixture = new Fixture();
		var upload = spy(file("a".repeat(2049)));
		assertThrows(IllegalStateException.class, () -> fixture.service.ingest(upload));
		assertTrue(fixture.budget.snapshot().stopped());
		verify(upload, never()).getBytes(); verifyNoInteractions(fixture.guard, fixture.store, fixture.tx);
	}

	@Test void qaChunkLimitIsEnforcedBeforeAnyVectorOrJdbcWork() {
		var fixture = new Fixture();
		var upload = file("🚀".repeat(500));
		assertTrue(upload.getSize() <= 2048);
		assertThrows(IllegalStateException.class, () -> fixture.service.ingest(upload));
		assertTrue(fixture.budget.snapshot().stopped()); verifyNoInteractions(fixture.store, fixture.tx);
	}

	@Test void failedIndexingRollsBackAndStopsTheQaSession() {
		var fixture = new Fixture();
		doThrow(new IllegalStateException("fake provider failure")).when(fixture.store).add(anyList());
		assertThrows(RuntimeException.class, () -> fixture.service.ingest(file("CIP-482")));
		verify(fixture.tx).rollback(fixture.status); verify(fixture.tx, never()).commit(any());
		assertTrue(fixture.budget.snapshot().stopped());
	}

	private MockMultipartFile file(String text) {
		return new MockMultipartFile("file", "QA-CIP-482.txt", "text/plain", text.getBytes(StandardCharsets.UTF_8));
	}
	private static class Fixture {
		final VectorStore store = mock(VectorStore.class);
		final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
		final SimpleTransactionStatus status = new SimpleTransactionStatus();
		final AiConfigurationGuard guard = mock(AiConfigurationGuard.class);
		final RagQaBudget budget = new RagQaBudget();
		final KnowledgeIngestionService service;
		Fixture() {
			when(tx.getTransaction(any())).thenReturn(status);
			service = new KnowledgeIngestionService(store, guard, new TransactionTemplate(tx), budget);
		}
	}
}
