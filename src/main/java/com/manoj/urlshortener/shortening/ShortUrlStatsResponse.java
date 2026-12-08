package com.manoj.urlshortener.shortening;

import java.time.Instant;

public record ShortUrlStatsResponse(
		String code,
		String originalUrl,
		long totalClicks,
		Instant lastClickedAt,
		Instant createdAt,
		Instant expiresAt) {
}
