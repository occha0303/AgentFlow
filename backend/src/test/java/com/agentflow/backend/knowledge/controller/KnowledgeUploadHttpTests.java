package com.agentflow.backend.knowledge.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.servlet.autoconfigure.MultipartProperties;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.agentflow.backend.knowledge.model.KnowledgeUploadResponse;
import com.agentflow.backend.knowledge.service.KnowledgeIngestionService;

class KnowledgeUploadHttpTests {
	@TempDir Path tomcatDirectory;
	private AnnotationConfigWebApplicationContext context;
	private WebServer server;
	private KnowledgeIngestionService ingestion;
	private HttpClient client;
	private final AtomicLong ingestedFileSize = new AtomicLong();

	@BeforeEach
	void start() throws Exception {
		// Exercise the real servlet multipart limits, not MockMvc's already-parsed multipart requests.
		var values = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
		MultipartProperties limits = new Binder(new MapConfigurationPropertySource(values))
				.bind("spring.servlet.multipart", Bindable.of(MultipartProperties.class)).get();
		context = new AnnotationConfigWebApplicationContext();
		context.register(MvcConfiguration.class);
		var factory = new TomcatServletWebServerFactory(0);
		factory.setAddress(InetAddress.getByName("127.0.0.1"));
		factory.setBaseDirectory(tomcatDirectory.toFile());
		server = factory.getWebServer(servletContext -> {
			var registration = servletContext.addServlet("dispatcher", new DispatcherServlet(context));
			registration.setLoadOnStartup(1);
			registration.addMapping("/");
			registration.setMultipartConfig(limits.createMultipartConfig());
		});
		server.start();
		ingestion = context.getBean(KnowledgeIngestionService.class);
		when(ingestion.ingest(any())).thenAnswer(invocation -> {
			// Servlet parts are deleted when the request finishes; capture size while the upload is alive.
			ingestedFileSize.set(invocation.<MultipartFile>getArgument(0).getSize());
			return new KnowledgeUploadResponse("boundary.txt", 1, "INDEXED");
		});
		client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
				.version(HttpClient.Version.HTTP_1_1).build();
	}

	@AfterEach
	void stop() {
		if (client != null) client.shutdownNow();
		if (server != null) server.stop();
		if (context != null) context.close();
	}

	@Test
	void tenMiBFilePlusMultipartHeadersCanReachTheController() throws Exception {
		var response = upload(10 * 1024 * 1024);
		assertEquals(201, response.statusCode(), response.body());
		assertEquals(10L * 1024 * 1024, ingestedFileSize.get());
		verify(ingestion).ingest(any());
	}

	@Test
	void oneByteBeyondFileLimitIsRejectedBeforeIngestion() throws Exception {
		assertEquals(413, upload(10 * 1024 * 1024 + 1).statusCode());
		verifyNoInteractions(ingestion);
	}

	private HttpResponse<String> upload(int bytes) throws Exception {
		String boundary = "AgentFlowQaMultipartBoundary";
		var body = HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString("--" + boundary
				+ "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"boundary.txt\""
				+ "\r\nContent-Type: text/plain\r\n\r\n"), HttpRequest.BodyPublishers.ofByteArray(new byte[bytes]),
				HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/api/knowledge/files"))
				.timeout(Duration.ofSeconds(15)).expectContinue(true)
				.header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(body).build();
		return client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	@Configuration(proxyBeanMethods = false)
	@EnableWebMvc
	static class MvcConfiguration {
		@Bean KnowledgeIngestionService ingestion() { return mock(KnowledgeIngestionService.class); }
		@Bean KnowledgeController controller(KnowledgeIngestionService ingestion) { return new KnowledgeController(ingestion); }
		@Bean StandardServletMultipartResolver multipartResolver() { return new StandardServletMultipartResolver(); }
	}
}
