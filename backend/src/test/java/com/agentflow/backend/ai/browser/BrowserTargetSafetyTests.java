package com.agentflow.backend.ai.browser;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;

class BrowserTargetSafetyTests {
	@Test
	void sensitiveButtonTextAfterTheDisplayLimitIsStillBlocked() {
		Fixture fixture = new Fixture("button", "", "Ordinary demo label ".repeat(10) + "支付", "", "");
		fixture.assertBlocked("sensitive");
	}

	@Test
	void sensitiveAriaLabelAfterTheDisplayLimitIsStillBlocked() {
		Fixture fixture = new Fixture("button", "", "Continue", "Ordinary demo label ".repeat(10) + "delete", "");
		fixture.assertBlocked("sensitive");
	}

	@Test
	void sensitiveHrefAfterTheDisplayLimitIsStillBlocked() {
		Fixture fixture = new Fixture("a", "", "Continue", "", "https://example.com/" + "x".repeat(320) + "/checkout");
		fixture.assertBlocked("sensitive");
	}

	@Test
	void longBenignTargetCannotBeApprovedUsingOnlyItsTruncatedPrefix() {
		Fixture fixture = new Fixture("button", "", "Ordinary demo label ".repeat(10), "", "");
		fixture.assertBlocked("too long");
	}

	@Test
	void changedSuffixBehindTheSameDisplayedPrefixCannotBeApproved() {
		Fixture fixture = new Fixture("button", "", "Ordinary demo label ".repeat(10) + "original", "", "");
		BrowserElement original = fixture.descriptor();
		when(fixture.target.innerText()).thenReturn("Ordinary demo label ".repeat(10) + "changed");
		assertThrows(IllegalArgumentException.class, () -> fixture.validate(original));
	}

	@Test
	void nativeInputButtonValueIsCheckedForSensitiveActions() {
		Fixture fixture = new Fixture("input", "submit", "", "", "");
		when(fixture.target.getAttribute("value")).thenReturn("Delete account");
		fixture.assertBlocked("sensitive");
	}

	@Test
	void ordinaryShortButtonsRemainAvailableForApprovalPreparation() {
		Fixture fixture = new Fixture("button", "", "Continue", "", "");
		assertDoesNotThrow(() -> fixture.validate(fixture.descriptor()));
		verify(fixture.target, never()).click();
		verify(fixture.target, never()).fill(anyString());
	}

	@Test
	void clickingANativeSubmitControlCannotBypassDemoFormRestriction() {
		Fixture fixture = new Fixture("button", "submit", "Continue", "", "");
		fixture.nonSensitiveForm();
		when(fixture.page.url()).thenReturn("https://public-site.test/preferences");
		when(fixture.page.title()).thenReturn("Preferences");
		fixture.assertBlocked("demo forms");
	}

	@Test
	void aButtonLabelContainingDemoDoesNotMakeThePageADemoForm() {
		Fixture fixture = new Fixture("button", "submit", "Continue to demo", "", "");
		fixture.nonSensitiveForm();
		when(fixture.page.url()).thenReturn("https://public-site.test/preferences");
		when(fixture.page.title()).thenReturn("Preferences");
		assertThrows(IllegalArgumentException.class, () -> ReflectionTestUtils.invokeMethod(fixture.service,
				"validateTarget", fixture.page, fixture.descriptor(), BrowserActionType.SUBMIT));
	}

	@Test
	void ordinaryClickDoesNotAuthorizeAnArbitraryPostWindow() {
		Fixture fixture = new Fixture("button", "button", "Continue", "", "");
		assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(fixture.service, "validateTarget",
				fixture.page, fixture.descriptor(), BrowserActionType.CLICK));
	}

	@Test
	void verifiedDemoSubmitRemainsSupportedIncludingClickOnSubmitButton() {
		Fixture fixture = new Fixture("button", "submit", "Continue", "", "");
		fixture.nonSensitiveForm();
		assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(fixture.service, "validateTarget",
				fixture.page, fixture.descriptor(), BrowserActionType.SUBMIT));
		assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(fixture.service, "validateTarget",
				fixture.page, fixture.descriptor(), BrowserActionType.CLICK));
	}

	@Test
	void displayLimitsCountUnicodeCodePointsRatherThanUtf16Units() {
		Fixture fixture = new Fixture("button", "button", "🚀".repeat(120), "", "");
		assertDoesNotThrow(() -> fixture.validate(fixture.descriptor()));
	}

	@Test
	void aSensitiveFormDestinationIsBlockedEvenWhenTheButtonLooksOrdinary() {
		Fixture fixture = new Fixture("button", "submit", "Continue", "", "");
		fixture.nonSensitiveForm();
		when(fixture.form.getAttribute("action")).thenReturn("/checkout");
		fixture.assertBlocked("sensitive form");
	}

	@Test
	void aSubmitButtonCannotOverrideTheFormWithASensitiveDestination() {
		Fixture fixture = new Fixture("button", "submit", "Continue", "", "");
		fixture.nonSensitiveForm();
		when(fixture.target.getAttribute("formaction")).thenReturn("/delete-account");
		fixture.assertBlocked("sensitive form");
	}

	@Test
	void aSubmitButtonCannotOpenAnotherTabViaItsFormTarget() {
		Fixture fixture = new Fixture("button", "submit", "Continue", "", "");
		fixture.nonSensitiveForm();
		when(fixture.target.getAttribute("formtarget")).thenReturn("_blank");
		fixture.assertBlocked("multiple tabs");
	}

	@Test
	void ordinaryInputValuesAreNotReadIntoSnapshotsOrSafetySummaries() {
		Fixture fixture = new Fixture("input", "text", "", "Ordinary text", "");
		ReflectionTestUtils.invokeMethod(fixture.service, "validateTarget", fixture.page,
				fixture.descriptor(), BrowserActionType.TYPE);
		verify(fixture.target, never()).getAttribute("value");
	}

	static class Fixture {
		final BrowserService service = new BrowserService();
		final Page page = mock(Page.class);
		final Locator target = mock(Locator.class);
		final Locator candidates = mock(Locator.class);
		final Locator form = mock(Locator.class);
		final Locator sensitiveInputs = mock(Locator.class);

		Fixture(String tag, String type, String text, String ariaLabel, String href) {
			when(page.url()).thenReturn("https://example.com/demo");
			when(page.title()).thenReturn("Public demo");
			when(page.locator(anyString())).thenReturn(candidates);
			when(candidates.count()).thenReturn(1);
			when(candidates.nth(0)).thenReturn(target);
			when(target.isVisible()).thenReturn(true);
			when(target.evaluate(anyString())).thenReturn(tag);
			when(target.innerText()).thenReturn(text);
			when(target.getAttribute("type")).thenReturn(type);
			when(target.getAttribute("aria-label")).thenReturn(ariaLabel);
			when(target.getAttribute("href")).thenReturn(href);
			when(target.locator("xpath=ancestor::form")).thenReturn(form);
		}

		void nonSensitiveForm() {
			when(form.count()).thenReturn(1);
			when(form.innerText()).thenReturn("Ordinary form");
			when(form.locator(anyString())).thenReturn(sensitiveInputs);
		}

		BrowserElement descriptor() {
			return ReflectionTestUtils.invokeMethod(service, "describe", target, "e1");
		}

		void validate(BrowserElement element) {
			ReflectionTestUtils.invokeMethod(service, "validateTarget", page, element, BrowserActionType.CLICK);
		}

		void assertBlocked(String reason) {
			IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> validate(descriptor()));
			assertTrue(error.getMessage().contains(reason));
			verify(target, never()).click();
			verify(target, never()).fill(anyString());
		}
	}
}
