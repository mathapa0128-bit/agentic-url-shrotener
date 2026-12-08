package com.manoj.urlshortener.shortening;

import java.time.Instant;

public record ClickRecordedEvent(String code, Instant clickedAt, String referrer) {
}
