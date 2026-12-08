package com.manoj.urlshortener.shortening;

import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;

@RestController
public class ShortUrlController {

	private static final int MAX_REFERRER_LENGTH = 512;

	private final ShortUrlService shortUrlService;

	public ShortUrlController(ShortUrlService shortUrlService) {
		this.shortUrlService = shortUrlService;
	}

	@PostMapping("/api/v1/urls")
	public ResponseEntity<CreateShortUrlResponse> create(@Valid @RequestBody CreateShortUrlRequest request) {
		ShortUrl shortUrl = shortUrlService.create(request.url(), request.alias(), request.expiresAt());

		URI location = ServletUriComponentsBuilder.fromCurrentContextPath()
				.path("/{code}")
				.buildAndExpand(shortUrl.getCode())
				.toUri();

		CreateShortUrlResponse response = new CreateShortUrlResponse(
				shortUrl.getCode(),
				location.toString(),
				shortUrl.getOriginalUrl(),
				shortUrl.getCreatedAt(),
				shortUrl.getExpiresAt());

		return ResponseEntity.created(location).body(response);
	}

	@GetMapping("/{code}")
	public ResponseEntity<Void> redirect(@PathVariable String code,
			@RequestHeader(value = HttpHeaders.REFERER, required = false) String referrer) {
		String originalUrl = shortUrlService.resolve(code, truncateReferrer(referrer));
		return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(originalUrl)).build();
	}

	@DeleteMapping("/api/v1/urls/{code}")
	public ResponseEntity<Void> delete(@PathVariable String code) {
		shortUrlService.delete(code);
		return ResponseEntity.noContent().build();
	}

	@GetMapping("/api/v1/urls/{code}/stats")
	public ShortUrlStatsResponse stats(@PathVariable String code) {
		return shortUrlService.stats(code);
	}

	private String truncateReferrer(String referrer) {
		if (referrer == null || referrer.length() <= MAX_REFERRER_LENGTH) {
			return referrer;
		}
		return referrer.substring(0, MAX_REFERRER_LENGTH);
	}
}

