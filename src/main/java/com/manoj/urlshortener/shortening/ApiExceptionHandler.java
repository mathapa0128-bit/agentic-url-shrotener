package com.manoj.urlshortener.shortening;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

@RestControllerAdvice
public class ApiExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

	@ExceptionHandler({ InvalidUrlException.class, InvalidAliasException.class, InvalidExpiryException.class })
	public ResponseEntity<ProblemDetail> handleBadRequest(RuntimeException ex) {
		return problemResponse(HttpStatus.BAD_REQUEST, ex.getMessage());
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ResponseEntity<ProblemDetail> handleValidationFailure(MethodArgumentNotValidException ex) {
		String detail = ex.getBindingResult().getFieldErrors().stream()
				.map(error -> error.getField() + ": " + error.getDefaultMessage())
				.collect(Collectors.joining(", "));
		return problemResponse(HttpStatus.BAD_REQUEST, detail.isBlank() ? "Validation failed" : detail);
	}

	@ExceptionHandler(HttpMessageNotReadableException.class)
	public ResponseEntity<ProblemDetail> handleUnreadableBody(HttpMessageNotReadableException ex) {
		return problemResponse(HttpStatus.BAD_REQUEST, "Request body is malformed or unreadable");
	}

	@ExceptionHandler(ShortUrlNotFoundException.class)
	public ResponseEntity<ProblemDetail> handleNotFound(ShortUrlNotFoundException ex) {
		return problemResponse(HttpStatus.NOT_FOUND, ex.getMessage());
	}

	@ExceptionHandler(AliasAlreadyTakenException.class)
	public ResponseEntity<ProblemDetail> handleConflict(AliasAlreadyTakenException ex) {
		return problemResponse(HttpStatus.CONFLICT, ex.getMessage());
	}

	@ExceptionHandler(ShortUrlExpiredException.class)
	public ResponseEntity<ProblemDetail> handleGone(ShortUrlExpiredException ex) {
		return problemResponse(HttpStatus.GONE, ex.getMessage());
	}

	@ExceptionHandler(CodeGenerationException.class)
	public ResponseEntity<ProblemDetail> handleServiceUnavailable(CodeGenerationException ex) {
		log.error("Code generation failed", ex);
		return problemResponse(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
	}

	@ExceptionHandler(Exception.class)
	public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex) {
		if (ex instanceof ErrorResponse errorResponse) {
			return ResponseEntity.status(errorResponse.getStatusCode())
					.headers(errorResponse.getHeaders())
					.body(errorResponse.getBody());
		}
		log.error("Unhandled exception while processing request", ex);
		return problemResponse(HttpStatus.INTERNAL_SERVER_ERROR,
				"An unexpected error occurred. Please try again later.");
	}

	private ResponseEntity<ProblemDetail> problemResponse(HttpStatus status, String detail) {
		return ResponseEntity.of(ProblemDetail.forStatusAndDetail(status, detail)).build();
	}
}
