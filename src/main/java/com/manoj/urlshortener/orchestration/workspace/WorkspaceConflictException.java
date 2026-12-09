package com.manoj.urlshortener.orchestration.workspace;

/**
 * Thrown when staged changes cannot be published to a workspace: another node changed one of
 * the same files since this node started, or publishing would exceed a workspace limit. The
 * workspace is left unchanged.
 */
public class WorkspaceConflictException extends RuntimeException {

	public WorkspaceConflictException(String message) {
		super(message);
	}
}
