package com.manoj.urlshortener.shortening;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;

@RestController
public class ShortUrlController {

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
	public ResponseEntity<Void> redirect(@PathVariable String code) {
		String originalUrl = shortUrlService.resolve(code);
		return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(originalUrl)).build();
	}

	@DeleteMapping("/api/v1/urls/{code}")
	public ResponseEntity<Void> delete(@PathVariable String code) {
		shortUrlService.delete(code);
		return ResponseEntity.noContent().build();
	}
}
