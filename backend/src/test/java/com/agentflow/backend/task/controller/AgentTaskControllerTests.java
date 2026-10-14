package com.agentflow.backend.task.controller;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.service.AgentTaskService;
import com.agentflow.backend.run.service.AgentRunService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AgentTaskControllerTests {
    @ParameterizedTest
    @ValueSource(strings = {
        "{}", "{\"title\":null}", "{\"title\":\"\"}", "{\"title\":\"   \"}",
        "{\"title\":123}", "{\"title\":true}", "{\"title\":{}}", "{\"title\":[]}"
    })
    void invalidBodiesReturnBadRequestWithoutDatabaseAccess(String body) throws Exception {
        var mapper = mock(AgentTaskMapper.class);
        var runs = mock(AgentRunService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new AgentTaskController(new AgentTaskService(mapper), runs)).build();
        mvc.perform(post("/api/tasks").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(mapper, runs);
    }
}
