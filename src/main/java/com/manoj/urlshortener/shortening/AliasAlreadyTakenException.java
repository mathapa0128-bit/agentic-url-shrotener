package com.manoj.urlshortener.shortening;

public class AliasAlreadyTakenException extends RuntimeException {

	public AliasAlreadyTakenException(String message) {
		super(message);
	}
}
