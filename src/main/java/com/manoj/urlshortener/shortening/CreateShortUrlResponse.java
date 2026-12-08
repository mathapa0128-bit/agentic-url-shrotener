package com.manoj.urlshortener.shortening;

import java.time.Instant;

public record CreateShortUrlResponse(
		String code,
		String shortUrl,
		String originalUrl,
		Instant createdAt,
		Instant expiresAt) {
}
