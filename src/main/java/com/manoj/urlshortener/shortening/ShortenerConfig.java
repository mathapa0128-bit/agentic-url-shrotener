package com.manoj.urlshortener.shortening;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class ShortenerConfig {

	private static final int CODE_LENGTH = 7;

	@Bean
	public Clock clock() {
		return Clock.systemUTC();
	}

	@Bean
	public CodeGenerator codeGenerator() {
		return new CodeGenerator(CODE_LENGTH);
	}
}
