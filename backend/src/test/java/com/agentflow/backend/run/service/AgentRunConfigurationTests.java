package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.model.AgentTask;

class AgentRunConfigurationTests {

	@Test
	void configuredRunStillQueuesOnlyItsRunId() {
		AgentTaskMapper tasks = mock(AgentTaskMapper.class);
		AgentRunMapper runs = mock(AgentRunMapper.class);
		AgentRunExecutionProducer producer = mock(AgentRunExecutionProducer.class);
		AiConfigurationGuard guard = mock(AiConfigurationGuard.class);
		when(tasks.selectById(6L)).thenReturn(new AgentTask());
		when(runs.insert(any(AgentRun.class))).thenAnswer(invocation -> {
			invocation.<AgentRun>getArgument(0).setRunId(123L);
			return 1;
		});
		AgentRunService service = new AgentRunService(tasks, runs, producer, null, null, null, null, null, null,
				mock(PlatformTransactionManager.class), mock(RunEventPublisher.class), guard);
		AgentRun result = service.requestRun(6L);
		assertEquals(AgentRunStatus.QUEUED, result.getStatus());
		assertNotNull(result.getCreatedAt());
		assertNull(result.getStartedAt());
		verify(guard).requireChat();
		verify(producer).send(123L);
	}

	@Test
	void missingKeyDoesNotInsertRunOrSendMessage() {
		AgentTaskMapper tasks = mock(AgentTaskMapper.class);
		AgentRunMapper runs = mock(AgentRunMapper.class);
		AgentRunExecutionProducer producer = mock(AgentRunExecutionProducer.class);
		AiConfigurationGuard guard = mock(AiConfigurationGuard.class);
		when(tasks.selectById(6L)).thenReturn(new AgentTask());
		doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AI_API_KEY is not configured"))
				.when(guard).requireChat();
		AgentRunService service = new AgentRunService(tasks, runs, producer, null, null, null, null, null, null,
				mock(PlatformTransactionManager.class), mock(RunEventPublisher.class), guard);
		ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> service.requestRun(6L));
		assertEquals(503, error.getStatusCode().value());
		verifyNoInteractions(runs, producer);
	}
}
