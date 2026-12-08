package com.manoj.urlshortener.shortening;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrlValidatorTest {

	private final UrlValidator validator = new UrlValidator();

	@ParameterizedTest
	@ValueSource(strings = {
			"ftp://example.com/file",
			"http://localhost/path",
			"http://LOCALHOST",
			"http://127.0.0.1/",
			"http://10.0.0.5/",
			"http://172.16.5.4/",
			"http://172.31.255.255/",
			"http://192.168.1.1/",
			"http://169.254.1.1/",
			"http://0.0.0.0/",
			"http://[::1]/",
			"http://[fe80::1]/",
			"http://[fc00::1]/"
	})
	void rejectsDisallowedUrls(String url) {
		assertThatThrownBy(() -> validator.validateUrl(url)).isInstanceOf(InvalidUrlException.class);
	}

	@Test
	void rejectsBlankUrl() {
		assertThatThrownBy(() -> validator.validateUrl(" ")).isInstanceOf(InvalidUrlException.class);
	}

	@Test
	void rejectsUrlExceedingMaxLength() {
		String tooLong = "https://example.com/" + "a".repeat(2048);

		assertThatThrownBy(() -> validator.validateUrl(tooLong)).isInstanceOf(InvalidUrlException.class);
	}

	@Test
	void rejectsUrlWithoutHost() {
		assertThatThrownBy(() -> validator.validateUrl("https:///path")).isInstanceOf(InvalidUrlException.class);
	}

	@Test
	void acceptsValidHttpUrl() {
		assertThatCode(() -> validator.validateUrl("http://example.com/path")).doesNotThrowAnyException();
	}

	@Test
	void acceptsValidHttpsUrl() {
		assertThatCode(() -> validator.validateUrl("https://example.com/path?q=1")).doesNotThrowAnyException();
	}

	@Test
	void rejectsAliasTooShort() {
		assertThatThrownBy(() -> validator.validateAlias("ab")).isInstanceOf(InvalidAliasException.class);
	}

	@Test
	void rejectsAliasTooLong() {
		String tooLong = "a".repeat(31);

		assertThatThrownBy(() -> validator.validateAlias(tooLong)).isInstanceOf(InvalidAliasException.class);
	}

	@Test
	void rejectsAliasWithInvalidCharacters() {
		assertThatThrownBy(() -> validator.validateAlias("bad alias!")).isInstanceOf(InvalidAliasException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = { "api", "API", "actuator", "Actuator", "admin", "ADMIN" })
	void rejectsReservedAliases(String alias) {
		assertThatThrownBy(() -> validator.validateAlias(alias)).isInstanceOf(InvalidAliasException.class);
	}

	@Test
	void acceptsValidAlias() {
		assertThatCode(() -> validator.validateAlias("my-alias_1")).doesNotThrowAnyException();
	}
}
