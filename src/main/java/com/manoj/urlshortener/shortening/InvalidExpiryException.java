package com.manoj.urlshortener.shortening;

public class InvalidExpiryException extends RuntimeException {

	public InvalidExpiryException(String message) {
		super(message);
	}
}
