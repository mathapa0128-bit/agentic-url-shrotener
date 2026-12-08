package com.manoj.urlshortener;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack test exercising the real H2 database with Flyway migrations applied.
 * No mocks are used: requests flow through the controller, service, repositories,
 * async click recording and the exception handler exactly as they would in production.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ShortUrlEndToEndTest {

	private static final Pattern CODE_PATTERN = Pattern.compile("\"code\"\\s*:\\s*\"([^\"]+)\"");

	@Autowired
	private MockMvc mockMvc;

	@Test
	void createsResolvesTracksClicksThenDeletesShortUrl() throws Exception {
		String createBody = mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"url\":\"https://example.com/e2e-target\"}"))
				.andExpect(status().isCreated())
				.andReturn()
				.getResponse()
				.getContentAsString();

		String code = extractCode(createBody);
		assertThat(code).isNotBlank();

		for (int i = 0; i < 3; i++) {
			mockMvc.perform(get("/{code}", code))
					.andExpect(status().isFound())
					.andExpect(header().string("Location", "https://example.com/e2e-target"));
		}

		await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
				mockMvc.perform(get("/api/v1/urls/{code}/stats", code))
						.andExpect(status().isOk())
						.andExpect(jsonPath("$.totalClicks").value(3)));

		mockMvc.perform(delete("/api/v1/urls/{code}", code))
				.andExpect(status().isNoContent());

		mockMvc.perform(get("/{code}", code))
				.andExpect(status().isNotFound());

		mockMvc.perform(get("/api/v1/urls/{code}/stats", code))
				.andExpect(status().isNotFound());
	}

	@Test
	void duplicateCustomAliasReturnsConflict() throws Exception {
		String alias = "e2e-alias-" + System.nanoTime();
		String body = "{\"url\":\"https://example.com/alias-target\",\"alias\":\"" + alias + "\"}";

		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content(body))
				.andExpect(status().isCreated());

		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content(body))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.status").value(409));
	}

	private static String extractCode(String json) {
		Matcher matcher = CODE_PATTERN.matcher(json);
		assertThat(matcher.find()).as("response body contains a 'code' field: %s", json).isTrue();
		return matcher.group(1);
	}
}

