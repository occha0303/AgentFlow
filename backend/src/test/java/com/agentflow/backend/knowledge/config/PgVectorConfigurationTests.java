package com.agentflow.backend.knowledge.config;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.TokenCountBatchingStrategy;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingType;

class PgVectorConfigurationTests {
	@Test
	void embeddingBatchingPreservesLiteralSpecialMarkers() {
		Document document = new Document("Literal <|endoftext|> and <|fim_prefix|> belong to this document.");
		assertThrows(UnsupportedOperationException.class,
				() -> new TokenCountBatchingStrategy().batch(List.of(document)));
		var batches = new PgVectorConfiguration().knowledgeBatchingStrategy().batch(List.of(document));
		assertEquals(List.of(List.of(document)), batches);
	}

	@Test
	void ordinaryEncodingDoesNotRemoveTheEmbeddingBatchBudget() {
		var encoding = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
		var documents = IntStream.range(0, 12).mapToObj(index -> new Document("a ".repeat(800).strip())).toList();
		var batches = new PgVectorConfiguration().knowledgeBatchingStrategy().batch(documents);
		assertEquals(2, batches.size());
		assertEquals(documents, batches.stream().flatMap(List::stream).toList());
		assertTrue(batches.stream().allMatch(batch -> batch.stream()
				.mapToInt(document -> encoding.countTokensOrdinary(document.getText())).sum() <= 7372));
	}

	@Test
	void smallInputsAreStillSplitAtTenRows() {
		var documents = IntStream.range(0, 23).mapToObj(index -> new Document("small fact " + index)).toList();
		var batches = new PgVectorConfiguration().knowledgeBatchingStrategy().batch(documents);
		assertEquals(List.of(10, 10, 3), batches.stream().map(List::size).toList());
		assertEquals(documents, batches.stream().flatMap(List::stream).toList());
	}

	@Test
	void oversizedSingleEmbeddingInputStillFailsBeforeCallingTheProvider() {
		assertThrows(IllegalArgumentException.class, () -> new PgVectorConfiguration().knowledgeBatchingStrategy()
				.batch(List.of(new Document("a ".repeat(8000)))));
	}
}
