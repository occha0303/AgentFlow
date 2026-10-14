package com.agentflow.backend.ai.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.SocketTimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;

import com.openai.errors.OpenAIServiceException;

class AiFailureMessagesTests {
	@Test
	void toolLimitFailureRemainsExplicitThroughWrappers() {
		assertEquals(AiFailureMessages.TOOL_CALL_LIMIT, AiFailureMessages.describeProviderFailure(
				new IllegalStateException("private wrapper", new IllegalStateException(AiFailureMessages.TOOL_CALL_LIMIT))));
		assertEquals(AiFailureMessages.TOOL_CALL_LIMIT, AiFailureMessages.describeProviderFailure(
				new IllegalStateException("private wrapper", mock(ToolCallLimitExceededException.class))));
	}

	@Test
	void wrappedProvider404IsDiagnosedWithoutPersistingProviderBody() {
		OpenAIServiceException provider = mock(OpenAIServiceException.class);
		when(provider.statusCode()).thenReturn(404);
		String message = AiFailureMessages.describeProviderFailure(new IllegalStateException("private-body", provider));
		assertTrue(message.contains("AI_BASE_URL and AI_MODEL"));
		assertFalse(message.contains("private-body"));
		verify(provider, never()).body();
	}

	@Test
	void wrappedTimeoutIsRecognized() {
		assertTrue(AiFailureMessages.describeProviderFailure(
				new IllegalStateException("Request failed", new SocketTimeoutException())).contains("timed out"));
	}
}
