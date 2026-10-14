package com.agentflow.backend.ai.web.search;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class TavilySearchService implements SearchService {

	private static final int MAX_RESULTS = 5;
	private static final int MAX_RESPONSE_BYTES = 1_000_000;

	private final RestClient restClient;
	private final String apiKey;
	private final HttpClient httpClient;
	private final ObjectMapper objectMapper = new ObjectMapper();

	@Autowired
	public TavilySearchService(RestClient.Builder restClientBuilder,
			@Value("${search.api.base-url:https://api.tavily.com}") String baseUrl,
			@Value("${search.api.key:}") String apiKey) {
		this(restClientBuilder, baseUrl, apiKey, Duration.ofSeconds(5), Duration.ofSeconds(15));
	}

	TavilySearchService(RestClient.Builder restClientBuilder, String baseUrl, String apiKey,
			Duration connectTimeout, Duration requestTimeout) {
		if (connectTimeout.isZero() || connectTimeout.isNegative()
				|| requestTimeout.isZero() || requestTimeout.isNegative()) {
			throw new IllegalArgumentException("Search timeouts must be positive");
		}
		// Never forward the API credential to a redirect target.
		this.httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout)
				.followRedirects(HttpClient.Redirect.NEVER).build();
		JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
		// Spring's timeout handler closes even a stalled response body at this deadline.
		factory.setReadTimeout(requestTimeout);
		this.restClient = restClientBuilder.baseUrl(removeTrailingSlash(baseUrl)).requestFactory(factory).build();
		this.apiKey = apiKey;
	}

	@Override
	public List<SearchResultItem> search(String query) {
		if (!StringUtils.hasText(query)) {
			throw new IllegalArgumentException("WebSearchTool failed: search query must not be blank");
		}
		if (!StringUtils.hasText(apiKey)) {
			throw new IllegalStateException("WebSearchTool failed: Search API key is not configured");
		}

		try {
			JsonNode response = restClient.post()
					.uri("/search")
					.header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
					.contentType(MediaType.APPLICATION_JSON)
					.body(Map.of("query", query.trim(), "max_results", MAX_RESULTS, "search_depth", "basic",
							"include_answer", false, "include_raw_content", false, "include_images", false))
					.exchange((request, responseMessage) -> {
						int status = responseMessage.getStatusCode().value();
						if (status < 200 || status >= 300) {
							responseMessage.getBody().close();
							throw new IllegalStateException("WebSearchTool failed: Tavily API returned " + status);
						}
						byte[] bytes = responseMessage.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
						if (bytes.length > MAX_RESPONSE_BYTES) {
							// Prevent RestClient cleanup from draining an unbounded response to EOF.
							responseMessage.getBody().close();
							throw new IllegalStateException("WebSearchTool failed: search response is too large");
						}
						try {
							JsonNode parsed = objectMapper.readTree(bytes);
							if (parsed == null || !parsed.path("results").isArray()) {
								throw new IllegalStateException("WebSearchTool failed: invalid search response");
							}
							return parsed;
						} catch (IOException exception) {
							// Do not expose provider response bodies, credentials, or parser excerpts.
							throw new IllegalStateException("WebSearchTool failed: invalid search response");
						}
					});
			return toSearchResults(response);
		} catch (RestClientResponseException exception) {
			throw new IllegalStateException("WebSearchTool failed: Tavily API returned "
					+ exception.getStatusCode().value());
		} catch (ResourceAccessException exception) {
			throw new IllegalStateException("WebSearchTool failed: network request failed");
		}
	}

	private List<SearchResultItem> toSearchResults(JsonNode response) {
		List<SearchResultItem> results = new ArrayList<>();
		if (response == null || !response.path("results").isArray()) {
			return results;
		}

		for (JsonNode result : response.path("results")) {
			if (results.size() == MAX_RESULTS) {
				break;
			}
			String url = result.path("url").asText("").trim();
			if (!StringUtils.hasText(url)) {
				continue;
			}
			results.add(new SearchResultItem(result.path("title").asText("").trim(), url,
					result.path("content").asText("").trim()));
		}
		return results;
	}

	private String removeTrailingSlash(String baseUrl) {
		return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
	}

	@PreDestroy
	public void shutdown() {
		httpClient.shutdownNow();
	}
}
