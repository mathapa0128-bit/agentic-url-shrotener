package com.manoj.urlshortener.shortening;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ClickRecorder {

	private static final Logger log = LoggerFactory.getLogger(ClickRecorder.class);

	private final ShortUrlRepository shortUrlRepository;
	private final ClickEventRepository clickEventRepository;
	private final ClickRecorder self;

	public ClickRecorder(ShortUrlRepository shortUrlRepository, ClickEventRepository clickEventRepository,
			@Lazy ClickRecorder self) {
		this.shortUrlRepository = shortUrlRepository;
		this.clickEventRepository = clickEventRepository;
		this.self = self;
	}

	@Async
	@EventListener
	public void onClickRecorded(ClickRecordedEvent event) {
		try {
			self.recordClick(event);
		}
		catch (Exception ex) {
			log.error("Failed to record click for code '{}'", event.code(), ex);
		}
	}

	@Transactional
	public void recordClick(ClickRecordedEvent event) {
		shortUrlRepository.findByCodeAndDeletedFalse(event.code()).ifPresent(shortUrl -> {
			shortUrlRepository.incrementClickCount(event.code());
			clickEventRepository.save(new ClickEvent(shortUrl.getId(), event.clickedAt(), event.referrer()));
		});
	}
}
