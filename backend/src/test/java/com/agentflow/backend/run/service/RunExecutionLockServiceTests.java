package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class RunExecutionLockServiceTests {

	@Test
	void defaultLeaseKeyAndTtlRemainUnchanged() {
		var redis = redis();
		var locks = new RunExecutionLockService(redis, 900);
		var lease = locks.tryAcquire(7L).orElseThrow();
		assertEquals("agentflow:run:lock:7", lease.key());
		assertFalse(lease.token().isBlank());
		verify(redis.opsForValue()).setIfAbsent(lease.key(), lease.token(), Duration.ofSeconds(900));
	}

	@Test
	void acquireRenewReleaseAndRecoveryCheckStayWithinTheQaNamespace() {
		var redis = redis();
		var locks = new RunExecutionLockService(redis, 900, "agentflow:qa:qa_oct14:run:lock:");
		var lease = locks.tryAcquire(7L).orElseThrow();
		assertEquals("agentflow:qa:qa_oct14:run:lock:7", lease.key());
		when(redis.hasKey(lease.key())).thenReturn(true);
		assertTrue(locks.isHeld(7L));
		when(redis.execute(any(RedisScript.class), eq(List.of(lease.key())), eq(lease.token()), eq("900"))).thenReturn(1L);
		assertTrue(locks.renew(lease));
		locks.release(lease);
		verify(redis).execute(any(RedisScript.class), eq(List.of(lease.key())), eq(lease.token()), eq("900"));
		verify(redis).execute(any(RedisScript.class), eq(List.of(lease.key())), eq(lease.token()));
		verify(redis, never()).hasKey("agentflow:run:lock:7");
		var key = ArgumentCaptor.forClass(String.class);
		verify(redis.opsForValue()).setIfAbsent(key.capture(), anyString(), eq(Duration.ofSeconds(900)));
		assertEquals(lease.key(), key.getValue());
	}

	@Test
	void invalidPrefixFailsBeforeAnyRedisOperation() {
		var redis = mock(StringRedisTemplate.class);
		for (String prefix : new String[] { null, "", " ", "without-delimiter" }) {
			assertThrows(IllegalArgumentException.class, () -> new RunExecutionLockService(redis, 900, prefix));
		}
		verifyNoInteractions(redis);
	}

	@SuppressWarnings("unchecked")
	private static StringRedisTemplate redis() {
		var redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
		return redis;
	}
}
