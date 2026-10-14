package com.agentflow.backend.ai.tool;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

import com.agentflow.backend.ai.browser.BrowserPageSnapshot;
import com.agentflow.backend.ai.browser.BrowserService;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.ai.web.UrlReaderService;
import com.agentflow.backend.ai.web.WebPageContent;
import com.agentflow.backend.ai.web.search.SearchResultItem;
import com.agentflow.backend.ai.web.search.SearchService;
import com.agentflow.backend.knowledge.model.KnowledgeResult;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;
import com.agentflow.backend.run.service.RunHeartbeatService;
import com.agentflow.backend.step.model.AgentStep;
import com.agentflow.backend.step.service.AgentStepService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ToolUnicodeSummaryTests {
    @Test
    void browserTraceAndTitleNeverSplitAnEmojiAtTheSummaryBoundary() {
        var steps = mock(AgentStepService.class);
        var step = new AgentStep();
        step.setId(9L);
        when(steps.startStep(eq(7L), eq(3), eq("BROWSER"), anyString())).thenReturn(step);
        var trace = new AgentToolTraceRecorder(7L, steps, mock(RunHeartbeatService.class), 3, () -> {});
        String url = boundaryText(496);
        var browser = mock(BrowserService.class);
        var snapshot = new BrowserPageSnapshot(url, boundaryText(146), boundaryText(296), List.of());
        when(browser.open(url)).thenReturn(snapshot);
        var usage = new ToolUsageRecorder();
        assertSame(snapshot, new BrowserTool(browser, usage, trace).openWebPage(url));

        var input = ArgumentCaptor.forClass(String.class);
        verify(steps).startStep(eq(7L), eq(3), eq("BROWSER"), input.capture());
        assertEquals(500, codePoints(input.getValue()));
        assertTrue(input.getValue().contains("😀"));
        assertValidUnicode(input.getValue());
        var output = ArgumentCaptor.forClass(String.class);
        verify(steps).completeStep(eq(9L), output.capture());
        assertTrue(codePoints(output.getValue()) <= 500);
        assertTrue(output.getValue().contains("😀"));
        assertValidUnicode(output.getValue());
        usage.getUsageDetails().forEach(ToolUnicodeSummaryTests::assertValidUnicode);
    }

    @Test
    void searchQueryAndSnippetUseCodePointBoundaries() {
        var search = mock(SearchService.class);
        String query = boundaryText(156);
        when(search.search(query)).thenReturn(List.of(new SearchResultItem("QA", "https://example.com", boundaryText(696))));
        var usage = new ToolUsageRecorder();
        String result = new WebSearchTool(search, usage).searchWeb(query);
        assertTrue(result.contains("😀"));
        assertValidUnicode(result);
        assertTrue(usage.getUsageDetails().getFirst().contains("😀"));
        usage.getUsageDetails().forEach(ToolUnicodeSummaryTests::assertValidUnicode);
    }

    @Test
    void knowledgeQueryAndChunkUseCodePointBoundaries() {
        var knowledge = mock(KnowledgeSearchService.class);
        String query = boundaryText(156);
        when(knowledge.search(query)).thenReturn(List.of(new KnowledgeResult(boundaryText(1196), "QA.txt")));
        var usage = new ToolUsageRecorder();
        String result = new KnowledgeSearchTool(knowledge, usage).searchKnowledge(query);
        assertTrue(result.contains("😀"));
        assertValidUnicode(result);
        assertTrue(usage.getUsageDetails().getFirst().contains("😀"));
        usage.getUsageDetails().forEach(ToolUnicodeSummaryTests::assertValidUnicode);
    }

    @Test
    void urlTraceUsesCodePointBoundaries() {
        var reader = mock(UrlReaderService.class);
        String url = boundaryText(176);
        when(reader.read(url)).thenReturn(new WebPageContent("QA", url, "QA content"));
        var usage = new ToolUsageRecorder();
        assertValidUnicode(new UrlReaderTool(reader, usage).readUrl(url));
        assertTrue(usage.getUsageDetails().getFirst().contains("😀"));
        usage.getUsageDetails().forEach(ToolUnicodeSummaryTests::assertValidUnicode);
    }

    private static String boundaryText(int prefixLength) {
        return "x".repeat(prefixLength) + "😀" + "y".repeat(100);
    }

    private static int codePoints(String value) { return value.codePointCount(0, value.length()); }

    private static void assertValidUnicode(String value) {
        assertEquals(value, new String(value.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8),
                "UTF-8 serialization must not replace a split surrogate with '?'");
    }
}
