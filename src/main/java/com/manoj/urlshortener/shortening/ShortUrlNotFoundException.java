package com.manoj.urlshortener.shortening;

public class ShortUrlNotFoundException extends RuntimeException {

	public ShortUrlNotFoundException(String message) {
		super(message);
	}
}
