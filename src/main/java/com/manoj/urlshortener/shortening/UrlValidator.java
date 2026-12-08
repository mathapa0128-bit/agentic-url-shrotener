package com.manoj.urlshortener.shortening;

import org.springframework.stereotype.Component;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class UrlValidator {

	private static final int MAX_URL_LENGTH = 2048;
	private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");

	private static final int ALIAS_MIN_LENGTH = 3;
	private static final int ALIAS_MAX_LENGTH = 30;
	private static final Pattern ALIAS_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{3,30}$");
	private static final Set<String> RESERVED_ALIASES = Set.of("api", "actuator", "admin");

	private static final Pattern IPV4_LITERAL_PATTERN = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

	public void validateUrl(String originalUrl) {
		if (originalUrl == null || originalUrl.isBlank()) {
			throw new InvalidUrlException("URL must not be blank");
		}
		if (originalUrl.length() > MAX_URL_LENGTH) {
			throw new InvalidUrlException("URL exceeds maximum length of " + MAX_URL_LENGTH + " characters");
		}

		URI uri;
		try {
			uri = new URI(originalUrl);
		}
		catch (URISyntaxException e) {
			throw new InvalidUrlException("URL is malformed: " + originalUrl);
		}

		String scheme = uri.getScheme();
		if (scheme == null || !ALLOWED_SCHEMES.contains(scheme.toLowerCase())) {
			throw new InvalidUrlException("URL scheme must be http or https: " + originalUrl);
		}

		String host = uri.getHost();
		if (host == null || host.isBlank()) {
			throw new InvalidUrlException("URL must contain a host: " + originalUrl);
		}

		if (isDisallowedHost(host)) {
			throw new InvalidUrlException("URL host is not allowed: " + host);
		}
	}

	public void validateAlias(String alias) {
		if (alias == null || !ALIAS_PATTERN.matcher(alias).matches()) {
			throw new InvalidAliasException(
					"Alias must be " + ALIAS_MIN_LENGTH + "-" + ALIAS_MAX_LENGTH
							+ " characters and contain only letters, digits, '_' or '-'");
		}
		if (RESERVED_ALIASES.contains(alias.toLowerCase())) {
			throw new InvalidAliasException("Alias '" + alias + "' is reserved");
		}
	}

	private boolean isDisallowedHost(String host) {
		String normalizedHost = stripBrackets(host);

		if (normalizedHost.equalsIgnoreCase("localhost")) {
			return true;
		}

		if (!isLiteralIpAddress(normalizedHost)) {
			// Not a literal IP address; treat as a regular public hostname (no DNS lookup here).
			return false;
		}

		try {
			InetAddress address = InetAddress.getByName(normalizedHost);
			return isDisallowedAddress(address);
		}
		catch (UnknownHostException e) {
			throw new InvalidUrlException("URL host could not be parsed: " + host);
		}
	}

	private boolean isDisallowedAddress(InetAddress address) {
		if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
				|| address.isAnyLocalAddress()) {
			return true;
		}
		if (address instanceof Inet6Address) {
			byte[] bytes = address.getAddress();
			// Unique local address range fc00::/7
			return (bytes[0] & 0xFE) == 0xFC;
		}
		return false;
	}

	private boolean isLiteralIpAddress(String host) {
		return IPV4_LITERAL_PATTERN.matcher(host).matches() || host.contains(":");
	}

	private String stripBrackets(String host) {
		if (host.startsWith("[") && host.endsWith("]")) {
			return host.substring(1, host.length() - 1);
		}
		return host;
	}
}
