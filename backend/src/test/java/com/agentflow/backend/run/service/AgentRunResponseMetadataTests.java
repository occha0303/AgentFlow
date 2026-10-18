package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.regex.Pattern;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import com.agentflow.backend.ai.browser.BrowserWriteService;
import com.agentflow.backend.ai.model.AgentAiExecutionResult;
import com.agentflow.backend.ai.model.AgentAiResponseMetadata;
import com.agentflow.backend.ai.service.AgentAiService;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.approval.service.MockWriteService;
import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.agentflow.backend.step.model.AgentStep;
import com.agentflow.backend.step.service.AgentStepService;
import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.model.AgentTask;
import com.agentflow.backend.task.model.AgentTaskStatus;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

/** All mappers/transactions/events mocked. Never connects to a database or queue. */
class AgentRunResponseMetadataTests {
	@BeforeAll static void lambdaMetadata() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "metadata-tests"), AgentRun.class);
	}

	@ParameterizedTest @ValueSource(strings = {"stop", "length", "unavailable"})
	void diagnosticsAreSavedBeforeThePreviewButFullAnswerAndRunStateAreUnchanged(String reason) {
		var tasks = mock(AgentTaskMapper.class);
		var runs = mock(AgentRunMapper.class);
		var steps = mock(AgentStepService.class);
		var ai = mock(AgentAiService.class);
		var tx = mock(PlatformTransactionManager.class);
		var events = mock(RunEventPublisher.class);
		var run = new AgentRun();
		run.setRunId(7L); run.setTaskId(6L); run.setStatus(AgentRunStatus.QUEUED);
		when(runs.selectById(7L)).thenReturn(run);
		when(tasks.selectById(6L)).thenReturn(new AgentTask(6L, "QA metadata", AgentTaskStatus.CREATED));
		when(tx.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
		when(runs.update(isNull(), any())).thenAnswer(invocation -> {
			LambdaUpdateWrapper<AgentRun> update = invocation.getArgument(1);
			String sql = update.getSqlSet(); // Materialize MyBatis parameter bindings.
			var state = Pattern.compile("status=.+?(MPGENVAL\\d+)").matcher(sql);
			assertTrue(state.find());
			run.setStatus((AgentRunStatus) update.getParamNameValuePairs().get(state.group(1)));
			var result = Pattern.compile("result_text=.+?(MPGENVAL\\d+)").matcher(sql);
			if (result.find()) run.setResultText((String) update.getParamNameValuePairs().get(result.group(1)));
			return 1;
		});
		when(steps.startStep(eq(7L), anyInt(), anyString(), anyString())).thenAnswer(invocation -> {
			var step = new AgentStep(); step.setId(((Integer) invocation.getArgument(1)).longValue()); return step;
		});
		String answer = "中文😀".repeat(400) + " public Greeting";
		var metadata = new AgentAiResponseMetadata(reason, 10L, 3L, 13L, "last_response");
		when(ai.execute(eq("QA metadata"), any())).thenReturn(new AgentAiExecutionResult(answer, List.of(), List.of(), metadata));
		var service = new AgentRunService(tasks, runs, mock(AgentRunExecutionProducer.class), steps, ai,
				mock(AgentApprovalService.class), mock(MockWriteService.class), mock(BrowserWriteService.class),
				mock(RunHeartbeatService.class), tx, events, mock(AiConfigurationGuard.class));
		service.executeRun(7L, () -> {});
		assertEquals(AgentRunStatus.COMPLETED, run.getStatus(), "length is a quality warning, not an execution failure");
		assertEquals(answer, run.getResultText(), "Never save the 500-character Step preview as the Run result");
		var preview = ArgumentCaptor.forClass(String.class);
		verify(steps).completeStep(eq(2L), preview.capture());
		assertTrue(preview.getValue().contains("finish_reason=" + reason));
		assertTrue(preview.getValue().contains("total_tokens=13"));
		assertEquals("length".equals(reason), preview.getValue().contains("answer may be incomplete"));
		assertTrue(preview.getValue().codePointCount(0, preview.getValue().length()) <= 500);
		verify(steps, never()).failStep(anyLong(), anyString());
		verify(events).resultReady(run);
	}
}
