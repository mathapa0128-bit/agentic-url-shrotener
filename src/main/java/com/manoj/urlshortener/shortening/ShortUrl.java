package com.manoj.urlshortener.shortening;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

@Entity
@Table(name = "short_url", uniqueConstraints = @UniqueConstraint(columnNames = "code"))
public class ShortUrl {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "code", nullable = false, length = 30, unique = true)
	private String code;

	@Column(name = "original_url", nullable = false, length = 2048)
	private String originalUrl;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "expires_at")
	private Instant expiresAt;

	@Column(name = "click_count", nullable = false)
	private long clickCount;

	@Column(name = "deleted", nullable = false)
	private boolean deleted;

	protected ShortUrl() {
		// required by JPA
	}

	public ShortUrl(String code, String originalUrl, Instant createdAt, Instant expiresAt) {
		this.code = code;
		this.originalUrl = originalUrl;
		this.createdAt = createdAt;
		this.expiresAt = expiresAt;
		this.clickCount = 0L;
		this.deleted = false;
	}

	public Long getId() {
		return id;
	}

	public String getCode() {
		return code;
	}

	public String getOriginalUrl() {
		return originalUrl;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

	public Instant getExpiresAt() {
		return expiresAt;
	}

	public long getClickCount() {
		return clickCount;
	}

	public boolean isDeleted() {
		return deleted;
	}

	public void markDeleted() {
		this.deleted = true;
	}

	public boolean isExpiredAt(Instant now) {
		return expiresAt != null && !expiresAt.isAfter(now);
	}
}
