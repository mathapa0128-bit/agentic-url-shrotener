package com.manoj.urlshortener.shortening;

public class ShortUrlExpiredException extends RuntimeException {

	public ShortUrlExpiredException(String message) {
		super(message);
	}
}
