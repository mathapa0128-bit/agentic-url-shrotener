package com.manoj.urlshortener.shortening;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "click_event")
public class ClickEvent {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "short_url_id", nullable = false)
	private Long shortUrlId;

	@Column(name = "clicked_at", nullable = false)
	private Instant clickedAt;

	@Column(name = "referrer", length = 512)
	private String referrer;

	protected ClickEvent() {
		// required by JPA
	}

	public ClickEvent(Long shortUrlId, Instant clickedAt, String referrer) {
		this.shortUrlId = shortUrlId;
		this.clickedAt = clickedAt;
		this.referrer = referrer;
	}

	public Long getId() {
		return id;
	}

	public Long getShortUrlId() {
		return shortUrlId;
	}

	public Instant getClickedAt() {
		return clickedAt;
	}

	public String getReferrer() {
		return referrer;
	}
}
