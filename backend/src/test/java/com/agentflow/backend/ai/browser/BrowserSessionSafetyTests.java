package com.agentflow.backend.ai.browser;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.agentflow.backend.ai.web.UrlSafetyValidator;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Route;

/** Real service/control flow with isolated browser I/O: never launches Chromium or writes to a public site. */
class BrowserSessionSafetyTests {
	@Test
	void ordinaryClickCannotSendEvenASameOriginPost() {
		var fixture = new BrowserTargetSafetyTests.Fixture("button", "button", "Continue", "", "");
		try (var browser = new BrowserHarness(fixture)) {
			Route post = request("https://example.com/demo/submit", "POST");
			doAnswer(invocation -> { browser.intercept(post); return null; }).when(fixture.target).click();
			assertThrows(IllegalArgumentException.class,
					() -> fixture.service.executeApproved(payload(fixture, BrowserActionType.CLICK), () -> {}));
			verify(post).abort();
			verify(post, never()).resume();
		}
	}

	@Test
	void clickingAVerifiedDemoSubmitControlCanSendSameOriginPost() {
		var fixture = new BrowserTargetSafetyTests.Fixture("button", "submit", "Continue", "", "");
		fixture.nonSensitiveForm();
		try (var browser = new BrowserHarness(fixture)) {
			Route post = request("https://example.com/demo/submit", "POST");
			doAnswer(invocation -> { browser.intercept(post); return null; }).when(fixture.target).click();
			var result = fixture.service.executeApproved(payload(fixture, BrowserActionType.CLICK), () -> {});
			assertEquals("Public demo", result.title());
			verify(post).resume();
			verify(post, never()).abort();
		}
	}

	@Test
	void verifiedDemoSubmissionStillCannotSendCrossOriginPost() {
		var fixture = new BrowserTargetSafetyTests.Fixture("button", "submit", "Continue", "", "");
		fixture.nonSensitiveForm();
		try (var browser = new BrowserHarness(fixture)) {
			Route post = request("https://other-site.test/submit", "POST");
			doAnswer(invocation -> { browser.intercept(post); return null; }).when(fixture.target).click();
			assertThrows(IllegalArgumentException.class,
					() -> fixture.service.executeApproved(payload(fixture, BrowserActionType.SUBMIT), () -> {}));
			verify(post).abort();
			verify(post, never()).resume();
		}
	}

	@Test
	void ordinaryClickCanStillNavigateWithPublicGet() {
		var fixture = new BrowserTargetSafetyTests.Fixture("button", "button", "Continue", "", "");
		try (var browser = new BrowserHarness(fixture)) {
			Route get = request("https://example.com/demo/details", "GET");
			doAnswer(invocation -> { browser.intercept(get); return null; }).when(fixture.target).click();
			assertDoesNotThrow(() -> fixture.service.executeApproved(payload(fixture, BrowserActionType.CLICK), () -> {}));
			verify(get).resume();
			verify(get, never()).abort();
		}
	}

	@Test
	void aStoredApprovalDoesNotPermitClickingASensitiveLongTarget() {
		var fixture = new BrowserTargetSafetyTests.Fixture("button", "button", "Ordinary demo label ".repeat(10) + "支付", "", "");
		try (var browser = new BrowserHarness(fixture)) {
			assertThrows(IllegalArgumentException.class,
					() -> fixture.service.executeApproved(payload(fixture, BrowserActionType.CLICK), () -> {}));
			verify(fixture.target, never()).click();
		}
	}

	@Test
	void typingCannotOpenAPostWindowThroughAnInputEventHandler() {
		var fixture = new BrowserTargetSafetyTests.Fixture("input", "text", "", "Ordinary text", "");
		try (var browser = new BrowserHarness(fixture)) {
			Route post = request("https://example.com/demo/submit", "POST");
			doAnswer(invocation -> { browser.intercept(post); return null; }).when(fixture.target).fill("ordinary text");
			assertThrows(IllegalArgumentException.class,
					() -> fixture.service.executeApproved(payload(fixture, BrowserActionType.TYPE), () -> {}));
			verify(post).abort();
			verify(post, never()).resume();
			verify(fixture.target, never()).getAttribute("value");
		}
	}

	private BrowserActionPayload payload(BrowserTargetSafetyTests.Fixture fixture, BrowserActionType action) {
		return new BrowserActionPayload(fixture.page.url(), "e1", action,
				action == BrowserActionType.TYPE ? "ordinary text" : null, fixture.descriptor());
	}

	private Route request(String url, String method) {
		Route route = mock(Route.class);
		Request request = mock(Request.class);
		when(route.request()).thenReturn(request);
		when(request.url()).thenReturn(url);
		when(request.method()).thenReturn(method);
		return route;
	}

	private static class BrowserHarness implements AutoCloseable {
		final MockedStatic<Playwright> playwrightFactory = mockStatic(Playwright.class);
		final MockedStatic<UrlSafetyValidator> dnsValidator = mockStatic(UrlSafetyValidator.class);
		final AtomicReference<Consumer<Route>> interceptor = new AtomicReference<>();

		BrowserHarness(BrowserTargetSafetyTests.Fixture fixture) {
			Playwright playwright = mock(Playwright.class);
			BrowserType chromium = mock(BrowserType.class);
			Browser browser = mock(Browser.class);
			BrowserContext context = mock(BrowserContext.class);
			Locator body = mock(Locator.class);
			playwrightFactory.when(Playwright::create).thenReturn(playwright);
			when(playwright.chromium()).thenReturn(chromium);
			when(chromium.launch(any(BrowserType.LaunchOptions.class))).thenReturn(browser);
			when(browser.newContext(any(Browser.NewContextOptions.class))).thenReturn(context);
			when(context.newPage()).thenReturn(fixture.page);
			when(fixture.page.locator("body")).thenReturn(body);
			when(body.innerText()).thenReturn("Controlled page summary");
			doAnswer(invocation -> {
				interceptor.set(invocation.getArgument(1));
				return null;
			}).when(context).route(eq("**/*"), any());
		}

		void intercept(Route route) {
			assertNotNull(interceptor.get());
			interceptor.get().accept(route);
		}

		@Override
		public void close() {
			dnsValidator.close();
			playwrightFactory.close();
		}
	}
}
