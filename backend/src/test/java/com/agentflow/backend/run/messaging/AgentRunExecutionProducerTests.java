package com.agentflow.backend.run.messaging;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

class AgentRunExecutionProducerTests {

	@Test
	void isolatedTopicSendsOnlyRunIdWithoutPublishingToTheBusinessTopic() {
		var template = mock(RocketMQTemplate.class);
		String topic = "agentflow-qa-run-qa_oct14";
		when(template.syncSend(eq(topic), any(AgentRunExecutionMessage.class))).thenReturn(result(SendStatus.SEND_OK));
		new AgentRunExecutionProducer(template, topic).send(7L);
		var message = ArgumentCaptor.forClass(AgentRunExecutionMessage.class);
		verify(template).syncSend(eq(topic), message.capture());
		assertEquals(7L, message.getValue().getRunId());
		verifyNoMoreInteractions(template);
	}

	@Test
	void acknowledgedSendStillPublishesOnlyTheRunIdOnTheExistingTopic() {
		var template = mock(RocketMQTemplate.class);
		when(template.syncSend(eq(AgentRunExecutionProducer.TOPIC), any(AgentRunExecutionMessage.class)))
				.thenReturn(result(SendStatus.SEND_OK));
		assertDoesNotThrow(() -> new AgentRunExecutionProducer(template).send(7L));
		var message = ArgumentCaptor.forClass(AgentRunExecutionMessage.class);
		verify(template).syncSend(eq(AgentRunExecutionProducer.TOPIC), message.capture());
		assertEquals(7L, message.getValue().getRunId());
		verifyNoMoreInteractions(template);
	}

	@ParameterizedTest
	@EnumSource(value = SendStatus.class, names = {"FLUSH_DISK_TIMEOUT", "FLUSH_SLAVE_TIMEOUT", "SLAVE_NOT_AVAILABLE"})
	void nonOkStatusIsUnconfirmedRatherThanSilentlyReportedAsSent(SendStatus status) {
		var template = mock(RocketMQTemplate.class);
		when(template.syncSend(eq(AgentRunExecutionProducer.TOPIC), any(AgentRunExecutionMessage.class)))
				.thenReturn(result(status));
		assertThrows(IllegalStateException.class, () -> new AgentRunExecutionProducer(template).send(7L));
	}

	@Test
	void missingSendResultIsUnconfirmed() {
		assertThrows(IllegalStateException.class, () -> new AgentRunExecutionProducer(mock(RocketMQTemplate.class)).send(7L));
	}

	@Test
	void transportExceptionPropagatesToTheDispatchRecoveryPolicy() {
		var template = mock(RocketMQTemplate.class);
		RuntimeException error = new IllegalStateException("Acknowledgement lost");
		when(template.syncSend(eq(AgentRunExecutionProducer.TOPIC), any(AgentRunExecutionMessage.class))).thenThrow(error);
		assertSame(error, assertThrows(IllegalStateException.class, () -> new AgentRunExecutionProducer(template).send(7L)));
	}

	private static SendResult result(SendStatus status) {
		var result = new SendResult();
		result.setSendStatus(status);
		return result;
	}
}
