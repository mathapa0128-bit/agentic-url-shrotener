package com.manoj.urlshortener.orchestration.policy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Denies writes whose content looks like it contains a credential. The reason names the kind
 * of secret found, never the text itself. This is a pattern scan, so it catches common shapes
 * (cloud keys, private keys, tokens, literal passwords) and nothing more.
 */
public final class NoSecretsRule implements PolicyRule {

	private static final Map<String, Pattern> PATTERNS = new LinkedHashMap<>();

	static {
		PATTERNS.put("AWS access key", Pattern.compile("AKIA[0-9A-Z]{16}"));
		PATTERNS.put("private key", Pattern.compile("-----BEGIN (?:[A-Z]+ )?PRIVATE KEY-----"));
		PATTERNS.put("GitHub token", Pattern.compile("gh[pousr]_[A-Za-z0-9]{36,}"));
		PATTERNS.put("quoted credential", Pattern.compile(
				"(?i)(?:password|passwd|secret|api[_-]?key|token)\\s*[:=]\\s*[\"'][^\"'\\s$]{8,}[\"']"));
		PATTERNS.put("config credential", Pattern.compile(
				"(?im)^\\s*[\\w.-]*(?:password|passwd|secret|api[_-]?key|token)\\s*[:=]\\s*[^\\s\"'$#{][^\\s]{7,}$"));
	}

	@Override
	public String name() {
		return "no-secrets";
	}

	@Override
	public PolicyDecision evaluate(ChangeRequest request) {
		if (request.content() == null) {
			return PolicyDecision.allow();
		}
		for (Map.Entry<String, Pattern> entry : PATTERNS.entrySet()) {
			if (entry.getValue().matcher(request.content()).find()) {
				return PolicyDecision.deny(name(), "content looks like it contains a " + entry.getKey());
			}
		}
		return PolicyDecision.allow();
	}
}
