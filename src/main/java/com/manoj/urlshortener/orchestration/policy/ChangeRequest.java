package com.manoj.urlshortener.orchestration.policy;

/**
 * A proposed change to one workspace file. The path is deliberately not validated here, so
 * a rule can reject a malicious path instead of the request failing to exist. A delete has
 * no content.
 */
public record ChangeRequest(Kind kind, String path, String content) {

	public enum Kind {
		WRITE,
		DELETE
	}

	public ChangeRequest {
		if (kind == null) {
			throw new IllegalArgumentException("kind must not be null");
		}
		if (kind == Kind.WRITE && content == null) {
			throw new IllegalArgumentException("a write needs content");
		}
		if (kind == Kind.DELETE && content != null) {
			throw new IllegalArgumentException("a delete must not carry content");
		}
	}

	public static ChangeRequest write(String path, String content) {
		return new ChangeRequest(Kind.WRITE, path, content);
	}

	public static ChangeRequest delete(String path) {
		return new ChangeRequest(Kind.DELETE, path, null);
	}
}
