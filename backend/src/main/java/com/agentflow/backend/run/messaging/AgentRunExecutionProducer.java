package com.agentflow.backend.run.messaging;

import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

@Component
public class AgentRunExecutionProducer {

	public static final String TOPIC = "agent-run-execution";

	private final RocketMQTemplate rocketMQTemplate;
	private final String topic;

	public AgentRunExecutionProducer(RocketMQTemplate rocketMQTemplate) {
		this(rocketMQTemplate, TOPIC);
	}

	@Autowired
	public AgentRunExecutionProducer(RocketMQTemplate rocketMQTemplate,
			@Value("${agent.run.mq.topic:agent-run-execution}") String topic) {
		this.rocketMQTemplate = rocketMQTemplate;
		this.topic = topic;
	}

	public void send(Long runId) {
		SendResult result = rocketMQTemplate.syncSend(topic, new AgentRunExecutionMessage(runId));
		if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
			// A missing/non-OK acknowledgement does not prove the Broker missed the message.
			throw new IllegalStateException("Agent run MQ delivery could not be confirmed");
		}
	}
}
