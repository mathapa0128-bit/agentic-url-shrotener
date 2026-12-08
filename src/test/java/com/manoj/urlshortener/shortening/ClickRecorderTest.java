package com.manoj.urlshortener.shortening;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ClickRecorderTest {

	@Mock
	private ShortUrlRepository shortUrlRepository;

	@Mock
	private ClickEventRepository clickEventRepository;

	@Mock
	private ClickRecorder self;

	private ClickRecorder recorder;

	@BeforeEach
	void setUp() {
		recorder = new ClickRecorder(shortUrlRepository, clickEventRepository, self);
	}

	@Test
	void recordClickIncrementsCountAndInsertsClickEventForActiveLink() {
		Instant clickedAt = Instant.parse("2026-01-01T00:00:00Z");
		ShortUrl shortUrl = new ShortUrl("abc1234", "https://example.com", clickedAt.minusSeconds(10), null);
		setId(shortUrl, 42L);
		when(shortUrlRepository.findByCodeAndDeletedFalse("abc1234")).thenReturn(Optional.of(shortUrl));
		ClickRecordedEvent event = new ClickRecordedEvent("abc1234", clickedAt, "https://referrer.example");

		recorder.recordClick(event);

		verify(shortUrlRepository).incrementClickCount("abc1234");
		ArgumentCaptor<ClickEvent> captor = ArgumentCaptor.forClass(ClickEvent.class);
		verify(clickEventRepository).save(captor.capture());
		ClickEvent saved = captor.getValue();
		assertThat(saved.getShortUrlId()).isEqualTo(42L);
		assertThat(saved.getClickedAt()).isEqualTo(clickedAt);
		assertThat(saved.getReferrer()).isEqualTo("https://referrer.example");
	}

	@Test
	void recordClickDoesNothingWhenShortUrlMissingOrDeleted() {
		when(shortUrlRepository.findByCodeAndDeletedFalse("missing")).thenReturn(Optional.empty());
		ClickRecordedEvent event = new ClickRecordedEvent("missing", Instant.now(), null);

		recorder.recordClick(event);

		verify(shortUrlRepository, never()).incrementClickCount(any());
		verify(clickEventRepository, never()).save(any());
	}

	@Test
	void onClickRecordedSwallowsExceptionsThrownBySelf() {
		ClickRecordedEvent event = new ClickRecordedEvent("abc1234", Instant.now(), null);
		doThrow(new RuntimeException("boom")).when(self).recordClick(event);

		assertThatCode(() -> recorder.onClickRecorded(event)).doesNotThrowAnyException();

		verify(self).recordClick(event);
	}

	@Test
	void onClickRecordedDelegatesToSelfOnSuccess() {
		ClickRecordedEvent event = new ClickRecordedEvent("abc1234", Instant.now(), null);

		recorder.onClickRecorded(event);

		verify(self).recordClick(event);
	}

	private static void setId(ShortUrl shortUrl, Long id) {
		try {
			var field = ShortUrl.class.getDeclaredField("id");
			field.setAccessible(true);
			field.set(shortUrl, id);
		}
		catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}
}
