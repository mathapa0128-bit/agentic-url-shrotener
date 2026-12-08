package com.manoj.urlshortener.shortening;

import java.security.SecureRandom;

public class CodeGenerator {

	private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

	private final int length;
	private final SecureRandom random = new SecureRandom();

	public CodeGenerator(int length) {
		if (length <= 0) {
			throw new IllegalArgumentException("length must be positive");
		}
		this.length = length;
	}

	public String generate() {
		StringBuilder code = new StringBuilder(length);
		for (int i = 0; i < length; i++) {
			code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
		}
		return code.toString();
	}
}
