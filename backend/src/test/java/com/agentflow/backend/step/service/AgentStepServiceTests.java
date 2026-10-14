package com.agentflow.backend.step.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.agentflow.backend.run.service.RunEventPublisher;
import com.agentflow.backend.step.mapper.AgentStepMapper;
import com.agentflow.backend.step.model.AgentStep;
import com.agentflow.backend.step.model.AgentStepStatus;

class AgentStepServiceTests {
	@BeforeAll
	static void initializeLambdaMetadata() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "step-tests"), AgentStep.class);
	}

	@Test
	void failedRunCleanupIncludesWaitingAndPendingStepsAndPreservesTerminalSteps() {
		var mapper = mock(AgentStepMapper.class);
		var events = mock(RunEventPublisher.class);
		var rows = java.util.Arrays.stream(AgentStepStatus.values()).map(status -> {
			AgentStep step = new AgentStep();
			step.setId((long) status.ordinal() + 1);
			step.setRunId(7L);
			step.setStatus(status);
			return step;
		}).collect(Collectors.toCollection(java.util.ArrayList::new));
		AgentStep unrelated = new AgentStep();
		unrelated.setId(100L);
		unrelated.setRunId(8L);
		unrelated.setStatus(AgentStepStatus.WAITING_APPROVAL);
		rows.add(unrelated);
		when(mapper.selectList(any())).thenAnswer(invocation -> {
			LambdaQueryWrapper<AgentStep> query = invocation.getArgument(0);
			assertTrue(query.getSqlSegment().contains("run_id"));
			var whereValues = whereValues(query);
			assertTrue(whereValues.contains(7L));
			return rows.stream().filter(step -> step.getRunId().equals(7L)
					&& whereValues.contains(step.getStatus())).toList();
		});
		when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
			LambdaUpdateWrapper<AgentStep> update = invocation.getArgument(1);
			assertTrue(update.getSqlSegment().contains("run_id"));
			var whereValues = whereValues(update);
			assertTrue(whereValues.contains(7L));
			assertTrue(update.getSqlSet().contains("finished_at"));
			int updated = 0;
			for (AgentStep step : rows) {
				if (step.getRunId().equals(7L) && whereValues.contains(step.getStatus())) {
					step.setStatus(AgentStepStatus.FAILED);
					updated++;
				}
			}
			return updated;
		});
		when(mapper.selectById(anyLong())).thenAnswer(invocation -> rows.stream()
				.filter(step -> step.getId().equals(invocation.getArgument(0))).findFirst().orElse(null));
		var service = new AgentStepService(mapper, events);
		service.failUnfinishedStepsForRun(7L, "Approved resume interrupted");
		assertEquals(AgentStepStatus.FAILED, rows.get(AgentStepStatus.WAITING_APPROVAL.ordinal()).getStatus(),
				"A FAILED Run must not leave an approval/execution Step waiting indefinitely");
		assertEquals(AgentStepStatus.FAILED, rows.get(AgentStepStatus.PENDING.ordinal()).getStatus());
		assertEquals(AgentStepStatus.FAILED, rows.get(AgentStepStatus.RUNNING.ordinal()).getStatus());
		assertEquals(AgentStepStatus.COMPLETED, rows.get(AgentStepStatus.COMPLETED.ordinal()).getStatus());
		assertEquals(AgentStepStatus.FAILED, rows.get(AgentStepStatus.FAILED.ordinal()).getStatus());
		assertEquals(AgentStepStatus.WAITING_APPROVAL, unrelated.getStatus());
		verify(events, times(3)).stepUpdate(any());
		verify(events, never()).stepUpdate(unrelated);
		verify(events, never()).stepUpdate(rows.get(AgentStepStatus.COMPLETED.ordinal()));
		verify(events, never()).stepUpdate(rows.get(AgentStepStatus.FAILED.ordinal()));
	}

	private static Set<Object> whereValues(Wrapper<AgentStep> wrapper) {
		// Evaluate only WHERE parameters, not the FAILED status in SET, using actual MyBatis wrappers.
		var matcher = Pattern.compile("MPGENVAL\\d+").matcher(wrapper.getSqlSegment());
		var values = new java.util.HashSet<Object>();
		while (matcher.find()) {
			var parameters = wrapper instanceof LambdaQueryWrapper<AgentStep> query
					? query.getParamNameValuePairs() : ((LambdaUpdateWrapper<AgentStep>) wrapper).getParamNameValuePairs();
			values.add(parameters.get(matcher.group()));
		}
		return values;
	}

	@Test
	void startBoundsUnicodeSummaryWithoutSplittingCharacters() {
		var service = new AgentStepService(mock(AgentStepMapper.class), mock(RunEventPublisher.class));
		String emoji = new String(Character.toChars(0x1f600));
		var step = service.startStep(7L, 1, "BROWSER", emoji.repeat(600));
		assertEquals(500, step.getInputSummary().codePointCount(0, step.getInputSummary().length()));
		assertEquals(emoji.repeat(497) + "...", step.getInputSummary());
	}

	@Test
	void preservesShortAndNullSummaries() {
		var service = new AgentStepService(mock(AgentStepMapper.class), mock(RunEventPublisher.class));
		assertNull(service.startStep(7L, 1, "PLAN", null).getInputSummary());
		assertEquals("short", service.startStep(7L, 2, "PLAN", "short").getInputSummary());
	}

	@Test
	void allSummaryAndFailureUpdatesFitDatabaseColumns() {
		var mapper = mock(AgentStepMapper.class);
		when(mapper.selectList(any())).thenReturn(List.of());
		when(mapper.update(isNull(), any())).thenAnswer(invocation -> {
			LambdaUpdateWrapper<AgentStep> update = invocation.getArgument(1);
			update.getSqlSegment();
			update.getSqlSet();
			assertTrue(update.getParamNameValuePairs().values().stream()
					.filter(String.class::isInstance).map(String.class::cast)
					.allMatch(value -> value.codePointCount(0, value.length()) <= 500));
			return 1;
		});
		var service = new AgentStepService(mapper, mock(RunEventPublisher.class));
		String longText = "x".repeat(2_000);
		service.completeStep(1L, longText);
		service.failStep(1L, longText);
		service.waitForApproval(1L, longText);
		service.completeWaitingStep(1L, longText);
		service.failWaitingStep(1L, longText);
		service.failUnfinishedStepsForRun(7L, longText);
		verify(mapper, times(6)).update(isNull(), any());
	}
}
