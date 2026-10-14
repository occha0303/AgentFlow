package com.agentflow.backend.ai.web;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.net.URI;

import org.junit.jupiter.api.Test;

class UrlSafetyValidatorTests {

	@Test
	void rejectsCredentialsBeforeAnyNetworkLookup() {
		assertThrows(IllegalArgumentException.class,
				() -> UrlSafetyValidator.validatePublicHttpUrl(URI.create("https://user:secret@8.8.8.8/")));
	}

	@Test
	void blocksSpecialPurposeAndIpv6TranslationAddresses() {
		for (String address : new String[] { "100.64.0.1", "198.18.0.1", "192.0.2.1", "198.51.100.1",
				"203.0.113.1", "240.0.0.1", "[fc00::1]", "[64:ff9b::7f00:1]",
				"[2002:7f00:1::1]", "[2001:db8::1]", "[3fff::1]" }) {
			assertThrows(IllegalArgumentException.class,
					() -> UrlSafetyValidator.validatePublicHttpUrl(URI.create("http://" + address + "/")), address);
		}
	}

	@Test
	void acceptsPublicLiteralAddressesWithoutHttpRequests() {
		assertDoesNotThrow(() -> UrlSafetyValidator.validatePublicHttpUrl(URI.create("https://8.8.8.8/")));
		assertDoesNotThrow(() -> UrlSafetyValidator.validatePublicHttpUrl(URI.create("https://[2606:4700:4700::1111]/")));
	}

	@Test
	void blocksNonHttpProtocol() {
		assertThrows(IllegalArgumentException.class,
				() -> UrlSafetyValidator.validatePublicHttpUrl(URI.create("file:///etc/passwd")));
	}

	@Test
	void blocksLoopbackAddresses() {
		assertThrows(IllegalArgumentException.class,
				() -> UrlSafetyValidator.validatePublicHttpUrl(URI.create("http://127.0.0.1:8080/api/tasks")));
		assertThrows(IllegalArgumentException.class,
				() -> UrlSafetyValidator.validatePublicHttpUrl(URI.create("http://[::1]/")));
	}

	@Test
	void blocksPrivateIpv4Address() {
		assertThrows(IllegalArgumentException.class,
				() -> UrlSafetyValidator.validatePublicHttpUrl(URI.create("http://192.168.1.10/internal")));
	}
}
