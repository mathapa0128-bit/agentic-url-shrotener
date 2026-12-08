package com.manoj.urlshortener.shortening;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ShortUrlController.class)
class ShortUrlControllerTest {

	@Autowired
	private MockMvc mockMvc;

	@MockitoBean
	private ShortUrlService shortUrlService;

	@Test
	void createReturns201WithLocationHeaderAndBody() throws Exception {
		Instant createdAt = Instant.parse("2026-01-01T00:00:00Z");
		ShortUrl shortUrl = new ShortUrl("abc1234", "https://example.com", createdAt, null);
		when(shortUrlService.create(any(), any(), any())).thenReturn(shortUrl);

		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"url\":\"https://example.com\"}"))
				.andExpect(status().isCreated())
				.andExpect(header().string("Location", Matchers.endsWith("/abc1234")))
				.andExpect(jsonPath("$.code").value("abc1234"))
				.andExpect(jsonPath("$.originalUrl").value("https://example.com"))
				.andExpect(jsonPath("$.shortUrl", Matchers.endsWith("/abc1234")));
	}

	@Test
	void redirectReturns302WithLocationHeaderAndEmptyBody() throws Exception {
		when(shortUrlService.resolve(eq("abc1234"), any())).thenReturn("https://example.com/target");

		mockMvc.perform(get("/abc1234"))
				.andExpect(status().isFound())
				.andExpect(header().string("Location", "https://example.com/target"))
				.andExpect(content().string(""));
	}

	@Test
	void deleteReturns204() throws Exception {
		mockMvc.perform(delete("/api/v1/urls/abc1234"))
				.andExpect(status().isNoContent());

		verify(shortUrlService).delete("abc1234");
	}

	@Test
	void blankUrlFailsBeanValidationWith400() throws Exception {
		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"url\":\"\"}"))
				.andExpect(status().isBadRequest());
	}

	@Test
	void malformedJsonBodyReturns400() throws Exception {
		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("not-json"))
				.andExpect(status().isBadRequest());
	}

	@Test
	void serviceInvalidUrlExceptionReturns400() throws Exception {
		when(shortUrlService.create(any(), any(), any()))
				.thenThrow(new InvalidUrlException("URL scheme must be http or https"));

		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"url\":\"ftp://example.com\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.detail").value("URL scheme must be http or https"));
	}

	@Test
	void serviceInvalidAliasExceptionReturns400() throws Exception {
		when(shortUrlService.create(any(), any(), any()))
				.thenThrow(new InvalidAliasException("Alias 'api' is reserved"));

		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"url\":\"https://example.com\",\"alias\":\"api\"}"))
				.andExpect(status().isBadRequest());
	}

	@Test
	void serviceInvalidExpiryExceptionReturns400() throws Exception {
		when(shortUrlService.create(any(), any(), any()))
				.thenThrow(new InvalidExpiryException("expiresAt must be in the future"));

		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"url\":\"https://example.com\",\"expiresAt\":\"2000-01-01T00:00:00Z\"}"))
				.andExpect(status().isBadRequest());
	}

	@Test
	void redirectNotFoundReturns404() throws Exception {
		when(shortUrlService.resolve(eq("missing"), any()))
				.thenThrow(new ShortUrlNotFoundException("Short URL not found: missing"));

		mockMvc.perform(get("/missing"))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.detail").value("Short URL not found: missing"));
	}

	@Test
	void deleteNotFoundReturns404() throws Exception {
		doThrow(new ShortUrlNotFoundException("Short URL not found: missing"))
				.when(shortUrlService).delete("missing");

		mockMvc.perform(delete("/api/v1/urls/missing"))
				.andExpect(status().isNotFound());
	}

	@Test
	void createAliasTakenReturns409() throws Exception {
		when(shortUrlService.create(any(), any(), any()))
				.thenThrow(new AliasAlreadyTakenException("Alias already taken: my-alias"));

		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"url\":\"https://example.com\",\"alias\":\"my-alias\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.detail").value("Alias already taken: my-alias"));
	}

	@Test
	void redirectExpiredLinkReturns410() throws Exception {
		when(shortUrlService.resolve(eq("expired"), any()))
				.thenThrow(new ShortUrlExpiredException("Short URL has expired: expired"));

		mockMvc.perform(get("/expired"))
				.andExpect(status().isGone())
				.andExpect(jsonPath("$.detail").value("Short URL has expired: expired"));
	}

	@Test
	void createCodeGenerationFailureReturns503() throws Exception {
		when(shortUrlService.create(any(), any(), any()))
				.thenThrow(new CodeGenerationException("Unable to generate a unique code after 5 attempts"));

		mockMvc.perform(post("/api/v1/urls")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"url\":\"https://example.com\"}"))
				.andExpect(status().isServiceUnavailable());
	}

	@Test
	void unexpectedExceptionReturns500WithoutLeakingMessage() throws Exception {
		when(shortUrlService.resolve(eq("boom"), any()))
				.thenThrow(new RuntimeException("sensitive internal detail: db-password=hunter2"));

		mockMvc.perform(get("/boom"))
				.andExpect(status().isInternalServerError())
				.andExpect(content().string(Matchers.not(Matchers.containsString("hunter2"))))
				.andExpect(content().string(Matchers.not(Matchers.containsString("sensitive"))))
				.andExpect(jsonPath("$.detail").value("An unexpected error occurred. Please try again later."));
	}

	@Test
	void unknownPathReturns404NotServerError() throws Exception {
		mockMvc.perform(get("/no/such/path"))
				.andExpect(status().isNotFound());
	}

	@Test
	void unsupportedMethodReturns405NotServerError() throws Exception {
		mockMvc.perform(put("/api/v1/urls"))
				.andExpect(status().isMethodNotAllowed());
	}

	@Test
	void statsReturns200WithBody() throws Exception {
		Instant createdAt = Instant.parse("2026-01-01T00:00:00Z");
		Instant lastClickedAt = Instant.parse("2026-01-01T01:00:00Z");
		ShortUrlStatsResponse stats = new ShortUrlStatsResponse("abc1234", "https://example.com", 5L, lastClickedAt,
				createdAt, null);
		when(shortUrlService.stats("abc1234")).thenReturn(stats);

		mockMvc.perform(get("/api/v1/urls/abc1234/stats"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("abc1234"))
				.andExpect(jsonPath("$.originalUrl").value("https://example.com"))
				.andExpect(jsonPath("$.totalClicks").value(5));
	}

	@Test
	void statsNotFoundReturns404() throws Exception {
		when(shortUrlService.stats("missing"))
				.thenThrow(new ShortUrlNotFoundException("Short URL not found: missing"));

		mockMvc.perform(get("/api/v1/urls/missing/stats"))
				.andExpect(status().isNotFound());
	}
}
