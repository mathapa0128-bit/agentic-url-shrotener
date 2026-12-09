package com.manoj.urlshortener.orchestration.agents;

/** The one thing a model-backed agent needs from a language model: text in, text out. */
@FunctionalInterface
public interface ModelClient {

	/**
	 * @throws ModelUnavailableException if the model cannot answer (no key, network down, rate limit,
	 *                                   timeout); the agent then falls back or fails
	 */
	String complete(String instructions, String prompt);

	/** The model could not be reached or refused to answer. The message must not contain secrets. */
	class ModelUnavailableException extends RuntimeException {

		public ModelUnavailableException(String message) {
			super(message);
		}

		public ModelUnavailableException(String message, Throwable cause) {
			super(message, cause);
		}
	}
}
