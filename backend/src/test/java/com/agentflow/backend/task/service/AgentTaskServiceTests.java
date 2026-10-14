package com.agentflow.backend.task.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.model.AgentTask;
import com.agentflow.backend.task.model.AgentTaskStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class AgentTaskServiceTests {
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n", "\u2003" })
    void blankTitlesNeverReachDatabase(String title) {
        var mapper = mock(AgentTaskMapper.class);
        var service = new AgentTaskService(mapper);
        var error = assertThrows(ResponseStatusException.class, () -> service.createTask(title));
        assertEquals(400, error.getStatusCode().value());
        verifyNoInteractions(mapper);
    }

    @Test
    void oversizedAsciiAndUnicodeTitlesNeverReachDatabase() {
        var mapper = mock(AgentTaskMapper.class);
        var service = new AgentTaskService(mapper);
        for (String title : new String[] { "a".repeat(256), "\uD83D\uDE80".repeat(256) }) {
            var error = assertThrows(ResponseStatusException.class, () -> service.createTask(title));
            assertEquals(400, error.getStatusCode().value());
        }
        verifyNoInteractions(mapper);
    }

    @Test
    void validTitleIsTrimmedAndCreatedStatusIsPreserved() {
        var mapper = mock(AgentTaskMapper.class);
        when(mapper.insert(any(AgentTask.class))).thenAnswer(invocation -> {
            invocation.<AgentTask>getArgument(0).setId(42L);
            return 1;
        });
        AgentTask task = new AgentTaskService(mapper).createTask("\u2003 Learn Java 21 \u2003");
        assertEquals(42L, task.getId());
        assertEquals("Learn Java 21", task.getTitle());
        assertEquals(AgentTaskStatus.CREATED, task.getStatus());
        verify(mapper).insert(task);
    }

    @Test
    void mysqlCharacterBoundaryCountsCodePointsNotUtf16Units() {
        var mapper = mock(AgentTaskMapper.class);
        String title = "\uD83D\uDE80".repeat(255);
        AgentTask task = new AgentTaskService(mapper).createTask(title);
        assertEquals(title, task.getTitle());
        assertEquals(255, task.getTitle().codePointCount(0, task.getTitle().length()));
        verify(mapper).insert(task);
    }
}
