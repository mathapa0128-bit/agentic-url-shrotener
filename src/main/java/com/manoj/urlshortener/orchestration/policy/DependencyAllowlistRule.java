package com.manoj.urlshortener.orchestration.policy;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * For a {@code pom.xml}, denies any dependency whose {@code groupId:artifactId} is not on the
 * allowlist. Fails closed: if the pom has dependency blocks this rule cannot parse (for
 * example artifactId before groupId), the change is denied rather than guessed at.
 */
public final class DependencyAllowlistRule implements PolicyRule {

	private static final Pattern PARSEABLE = Pattern
			.compile("<dependency>\\s*<groupId>([^<]+)</groupId>\\s*<artifactId>([^<]+)</artifactId>");
	private static final Pattern ANY_BLOCK = Pattern.compile("<dependency>");

	private final Set<String> allowed;

	public DependencyAllowlistRule(Set<String> allowed) {
		if (allowed == null) {
			throw new IllegalArgumentException("allowed must not be null");
		}
		this.allowed = Set.copyOf(allowed);
	}

	@Override
	public String name() {
		return "dependency-allowlist";
	}

	@Override
	public PolicyDecision evaluate(ChangeRequest request) {
		String path = request.path();
		boolean isPom = path != null && (path.equals("pom.xml") || path.endsWith("/pom.xml"));
		if (!isPom || request.content() == null) {
			return PolicyDecision.allow();
		}
		int parsed = 0;
		Matcher matcher = PARSEABLE.matcher(request.content());
		while (matcher.find()) {
			parsed++;
			String coordinate = matcher.group(1).trim() + ":" + matcher.group(2).trim();
			if (!allowed.contains(coordinate)) {
				return PolicyDecision.deny(name(), "dependency '" + coordinate + "' is not on the allowlist");
			}
		}
		int blocks = (int) ANY_BLOCK.matcher(request.content()).results().count();
		if (blocks != parsed) {
			return PolicyDecision.deny(name(), "pom has dependency blocks that could not be checked");
		}
		return PolicyDecision.allow();
	}
}
