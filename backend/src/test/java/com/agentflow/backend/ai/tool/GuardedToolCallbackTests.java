package com.agentflow.backend.ai.tool;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import com.agentflow.backend.run.service.RunExecutionWatchdog.LeaseLostException;

class GuardedToolCallbackTests {
	@Test
	void springAiTwoToolsEntryPointPreservesGuardedCallback() {
		var model = mock(ChatModel.class);
		when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
		var delegate = mock(ToolCallback.class);
		when(delegate.getToolDefinition()).thenReturn(ToolDefinition.builder()
				.name("TestTool").description("QA only").inputSchema("{\"type\":\"object\"}").build());
		var callback = new GuardedToolCallback(delegate, mock(Runnable.class));
		when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
			Prompt prompt = invocation.getArgument(0);
			var options = assertInstanceOf(ToolCallingChatOptions.class, prompt.getOptions());
			assertTrue(options.getToolCallbacks().contains(callback));
			return new ChatResponse(java.util.List.of(new Generation(new AssistantMessage("QA only"))));
		});
		assertEquals("QA only", ChatClient.builder(model).build().prompt().user("QA")
				.tools((Object[]) new ToolCallback[] { callback }).call().content());
	}
	@Test
	void lostLeaseNeverCallsDelegate() {
		var delegate = mock(ToolCallback.class);
		var guard = mock(Runnable.class);
		doThrow(new LeaseLostException()).when(guard).run();
		var callback = new GuardedToolCallback(delegate, guard);
		assertThrows(LeaseLostException.class, () -> callback.call("{}"));
		assertThrows(LeaseLostException.class, () -> callback.call("{}", new ToolContext(Map.of())));
		verifyNoInteractions(delegate);
	}

	@Test
	void lossDuringCallDiscardsReturnedResult() {
		var delegate = mock(ToolCallback.class);
		var guard = mock(Runnable.class);
		doNothing().doThrow(new LeaseLostException()).when(guard).run();
		when(delegate.call("{}")).thenReturn("must not escape");
		assertThrows(LeaseLostException.class, () -> new GuardedToolCallback(delegate, guard).call("{}"));
		verify(delegate, times(1)).call("{}");
		verify(guard, times(2)).run();
	}

	@Test
	void forwardsContextAndChecksBeforeAndAfterCall() {
		var delegate = mock(ToolCallback.class);
		var guard = mock(Runnable.class);
		var context = new ToolContext(Map.of("runId", 7L));
		when(delegate.call("{}", context)).thenReturn("ok");
		assertEquals("ok", new GuardedToolCallback(delegate, guard).call("{}", context));
		var order = inOrder(guard, delegate);
		order.verify(guard).run();
		order.verify(delegate).call("{}", context);
		order.verify(guard).run();
	}

	@Test
	void preservesToolDefinitionAndMetadata() {
		var delegate = mock(ToolCallback.class);
		var definition = mock(ToolDefinition.class);
		var metadata = mock(ToolMetadata.class);
		when(delegate.getToolDefinition()).thenReturn(definition);
		when(delegate.getToolMetadata()).thenReturn(metadata);
		var callback = new GuardedToolCallback(delegate, mock(Runnable.class));
		assertSame(definition, callback.getToolDefinition());
		assertSame(metadata, callback.getToolMetadata());
	}
}
