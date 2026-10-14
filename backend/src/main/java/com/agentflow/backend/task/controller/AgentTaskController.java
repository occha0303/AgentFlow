package com.agentflow.backend.task.controller;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.CrossOrigin;

import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.service.AgentRunService;
import com.agentflow.backend.task.model.AgentTask;
import com.agentflow.backend.task.service.AgentTaskService;

@RestController
@RequestMapping("/api/tasks")
@CrossOrigin(origins = { "http://localhost:5173", "http://127.0.0.1:5173" })
public class AgentTaskController {

	private final AgentTaskService agentTaskService;
	private final AgentRunService agentRunService;

	public AgentTaskController(AgentTaskService agentTaskService, AgentRunService agentRunService) {
		this.agentTaskService = agentTaskService;
		this.agentRunService = agentRunService;
	}

	@GetMapping
	public List<AgentTask> getAllTasks() {
		return agentTaskService.getAllTasks();
	}

	@PostMapping
	public AgentTask createTask(@RequestBody Map<String, Object> request) {
		Object title = request.get("title");
		if (title != null && !(title instanceof String)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Task title must be a string");
		}
		return agentTaskService.createTask((String) title);
	}

	@PostMapping("/{taskId}/run")
	public ResponseEntity<AgentRun> runTask(@PathVariable Long taskId) {
		return ResponseEntity.accepted().body(agentRunService.requestRun(taskId));
	}
}
