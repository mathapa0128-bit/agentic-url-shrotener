package com.manoj.urlshortener.shortening;

public class InvalidAliasException extends RuntimeException {

	public InvalidAliasException(String message) {
		super(message);
	}
}
