package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.mockito.ArgumentCaptor;

import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

class QueuedRunDispatchSchedulerTests {

	private final AgentRunMapper runs = mock(AgentRunMapper.class);
	private final AgentRunExecutionProducer producer = mock(AgentRunExecutionProducer.class);
	private final AtomicLong time = new AtomicLong();
	private final QueuedRunDispatchScheduler dispatcher = new QueuedRunDispatchScheduler(runs, producer, time::get);

	@BeforeAll
	static void initializeLambdaMetadata() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "dispatch-tests"), AgentRun.class);
	}

	@Test
	void onlyRepublishesTheExistingRunIdWithoutChangingTheDatabase() {
		AgentRun run = queued(7L);
		when(runs.selectList(any())).thenReturn(List.of(run));
		when(runs.selectById(7L)).thenReturn(run);
		dispatcher.dispatchQueuedRuns();
		verify(producer).send(7L);
		assertEquals(AgentRunStatus.QUEUED, run.getStatus());
		assertNull(run.getErrorMessage());
		assertNull(run.getStartedAt());
		assertNull(run.getFinishedAt());
		verify(runs).selectList(any());
		verify(runs).selectById(7L);
		verifyNoMoreInteractions(runs);
	}

	@ParameterizedTest
	@EnumSource(value = AgentRunStatus.class, names = {"RUNNING", "WAITING_APPROVAL", "COMPLETED", "FAILED"})
	void skipsRunsWhoseStatusChangedSinceTheQuery(AgentRunStatus status) {
		when(runs.selectList(any())).thenReturn(List.of(queued(7L)));
		AgentRun current = queued(7L);
		current.setStatus(status);
		when(runs.selectById(7L)).thenReturn(current);
		dispatcher.dispatchQueuedRuns();
		verifyNoInteractions(producer);
	}

	@Test
	void skipsDeletedRun() {
		when(runs.selectList(any())).thenReturn(List.of(queued(7L)));
		dispatcher.dispatchQueuedRuns();
		verifyNoInteractions(producer);
	}

	@Test
	void skipsQueuedRowsWithExecutionTimestampsOrUnverifiableAge() {
		List<AgentRun> ineligible = List.of(queued(1L), queued(2L), queued(3L), queued(4L));
		ineligible.get(0).setStartedAt(LocalDateTime.now().minusMinutes(5));
		ineligible.get(1).setFinishedAt(LocalDateTime.now().minusMinutes(5));
		ineligible.get(2).setCreatedAt(null);
		ineligible.get(3).setCreatedAt(LocalDateTime.now());
		when(runs.selectList(any())).thenReturn(ineligible);
		ineligible.forEach(run -> when(runs.selectById(run.getRunId())).thenReturn(run));
		dispatcher.dispatchQueuedRuns();
		verifyNoInteractions(producer);
	}

	@Test
	void mqFailureKeepsRunQueuedStopsThePassAndDoesNotStarveTheNextRun() {
		AgentRun first = queued(7L);
		AgentRun next = queued(8L);
		when(runs.selectList(any())).thenReturn(List.of(first, next), List.of(next));
		when(runs.selectById(7L)).thenReturn(first);
		when(runs.selectById(8L)).thenReturn(next);
		doThrow(new IllegalStateException("Broker unavailable")).when(producer).send(7L);
		dispatcher.dispatchQueuedRuns();
		verify(producer, never()).send(8L);
		assertEquals(AgentRunStatus.QUEUED, first.getStatus());
		assertNull(first.getFinishedAt());
		assertNull(first.getErrorMessage());
		dispatcher.dispatchQueuedRuns();
		verify(producer).send(8L);
		assertEquals(List.of(0L, 7L), queryCursors());
		verify(runs, never()).update(any(AgentRun.class), any());
	}

	@Test
	void boundedKeysetPagesAdvanceAndWrapWithoutCreatingNewRuns() {
		AgentRun first = queued(7L);
		AgentRun second = queued(11L);
		when(runs.selectList(any())).thenReturn(List.of(first), List.of(second), List.of(), List.of(first));
		when(runs.selectById(7L)).thenReturn(first);
		when(runs.selectById(11L)).thenReturn(second);
		dispatcher.dispatchQueuedRuns();
		dispatcher.dispatchQueuedRuns();
		dispatcher.dispatchQueuedRuns();
		assertEquals(List.of(0L, 7L, 11L, 0L), queryCursors());
		verify(producer, times(2)).send(7L);
		verify(producer).send(11L);
	}

	@Test
	void elapsedBudgetStopsAfterCurrentSendAndResumesAtTheNextRun() {
		AgentRun first = queued(7L);
		AgentRun next = queued(8L);
		when(runs.selectList(any())).thenReturn(List.of(first, next), List.of(next));
		when(runs.selectById(7L)).thenReturn(first);
		when(runs.selectById(8L)).thenReturn(next);
		doAnswer(invocation -> { time.addAndGet(10_000_000_000L); return null; }).when(producer).send(7L);
		dispatcher.dispatchQueuedRuns();
		verify(producer, never()).send(8L);
		dispatcher.dispatchQueuedRuns();
		verify(producer).send(8L);
		assertEquals(List.of(0L, 7L), queryCursors());
	}

	@Test
	void databaseFailureDoesNotSendOrMarkAnyRunAsFailed() {
		when(runs.selectList(any())).thenThrow(new IllegalStateException("Database unavailable"));
		assertDoesNotThrow(dispatcher::dispatchQueuedRuns);
		verifyNoInteractions(producer);
		verify(runs).selectList(any());
		verifyNoMoreInteractions(runs);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private List<Long> queryCursors() {
		ArgumentCaptor<LambdaQueryWrapper<AgentRun>> queries = ArgumentCaptor.forClass((Class) LambdaQueryWrapper.class);
		verify(runs, atLeastOnce()).selectList(queries.capture());
		return queries.getAllValues().stream().map(query -> {
			String sql = query.getSqlSegment();
			assertTrue(sql.contains("status ="));
			assertTrue(sql.contains("started_at IS NULL"));
			assertTrue(sql.contains("finished_at IS NULL"));
			assertTrue(sql.contains("created_at <"));
			assertTrue(sql.contains("id >"));
			assertTrue(sql.endsWith("ORDER BY id ASC LIMIT 10"));
			return query.getParamNameValuePairs().values().stream()
					.filter(Long.class::isInstance).map(Long.class::cast).findFirst().orElseThrow();
		}).toList();
	}

	private static AgentRun queued(Long id) {
		AgentRun run = new AgentRun();
		run.setRunId(id);
		run.setTaskId(9L);
		run.setStatus(AgentRunStatus.QUEUED);
		run.setCreatedAt(LocalDateTime.now().minusMinutes(5));
		return run;
	}
}
