package com.agentflow.backend.task.service;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.model.AgentTask;
import com.agentflow.backend.task.model.AgentTaskStatus;

@Service
public class AgentTaskService {

	private final AgentTaskMapper agentTaskMapper;

	public AgentTaskService(AgentTaskMapper agentTaskMapper) {
		this.agentTaskMapper = agentTaskMapper;
	}

	public List<AgentTask> getAllTasks() {
		return agentTaskMapper.selectList(null);
	}

	public AgentTask createTask(String title) {
		String normalizedTitle = title == null ? "" : title.strip();
		if (normalizedTitle.isBlank() || normalizedTitle.codePointCount(0, normalizedTitle.length()) > 255) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"Task title must contain 1 to 255 characters");
		}
		AgentTask task = new AgentTask(null, normalizedTitle, AgentTaskStatus.CREATED);
		agentTaskMapper.insert(task);
		return task;
	}

}
