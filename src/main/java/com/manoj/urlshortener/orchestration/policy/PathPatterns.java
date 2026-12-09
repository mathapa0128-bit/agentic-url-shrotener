package com.manoj.urlshortener.orchestration.policy;

import java.util.Collection;
import java.util.Locale;

/**
 * Shared path matching for rules. A pattern ending in {@code /} matches everything under that
 * directory; any other pattern matches one exact file. Matching ignores case, because the
 * workspace may later be written to a case-insensitive file system.
 */
final class PathPatterns {

	private PathPatterns() {
	}

	static boolean matchesAny(String path, Collection<String> patterns) {
		String lower = path.toLowerCase(Locale.ROOT);
		for (String pattern : patterns) {
			String p = pattern.toLowerCase(Locale.ROOT);
			if (p.endsWith("/") ? lower.startsWith(p) : lower.equals(p)) {
				return true;
			}
		}
		return false;
	}
}
