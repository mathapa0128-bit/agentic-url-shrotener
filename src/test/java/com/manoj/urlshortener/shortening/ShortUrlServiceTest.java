package com.manoj.urlshortener.shortening;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ShortUrlServiceTest {

    @Mock
    private ShortUrlRepository shortUrlRepository;

    @Mock
    private CodeGenerator codeGenerator;

    private final UrlValidator urlValidator = new UrlValidator();
    private final Instant fixedNow = Instant.parse("2026-01-01T00:00:00Z");
    private final Clock clock = Clock.fixed(fixedNow, ZoneOffset.UTC);

    private ShortUrlService service;

    @BeforeEach
    void setUp() {
        service = new ShortUrlService(shortUrlRepository, codeGenerator, urlValidator, clock);
    }

    @Test
    void createsShortUrlWithGeneratedCodeOnFirstAttempt() {
        when(codeGenerator.generate()).thenReturn("abc1234");
        when(shortUrlRepository.existsByCode("abc1234")).thenReturn(false);
        when(shortUrlRepository.saveAndFlush(any(ShortUrl.class))).thenAnswer(invocation -> invocation.getArgument(0));
        ShortUrl result = service.create("https://example.com", null, null);

        assertThat(result.getCode()).isEqualTo("abc1234");
        assertThat(result.getOriginalUrl()).isEqualTo("https://example.com");
        assertThat(result.getCreatedAt()).isEqualTo(fixedNow);
        verify(shortUrlRepository).saveAndFlush(any(ShortUrl.class));
    }

    @Test
    void createsShortUrlWithCustomAliasWhenAvailable() {
        when(shortUrlRepository.existsByCode("my-alias")).thenReturn(false);
        when(shortUrlRepository.saveAndFlush(any(ShortUrl.class))).thenAnswer(invocation -> invocation.getArgument(0));
        ShortUrl result = service.create("https://example.com", "my-alias", null);

        assertThat(result.getCode()).isEqualTo("my-alias");
    }

    @Test
    void retriesCodeGenerationOnCollisionThenSucceeds() {
        when(codeGenerator.generate()).thenReturn("dup0001", "free001");
        when(shortUrlRepository.existsByCode("dup0001")).thenReturn(true);
        when(shortUrlRepository.existsByCode("free001")).thenReturn(false);
        when(shortUrlRepository.saveAndFlush(any(ShortUrl.class))).thenAnswer(invocation -> invocation.getArgument(0));
        ShortUrl result = service.create("https://example.com", null, null);

        assertThat(result.getCode()).isEqualTo("free001");
        verify(codeGenerator, times(2)).generate();
    }

    @Test
    void throwsCodeGenerationExceptionWhenRetriesExhausted() {
        when(codeGenerator.generate()).thenReturn("collide");
        when(shortUrlRepository.existsByCode("collide")).thenReturn(true);

        assertThatThrownBy(() -> service.create("https://example.com", null, null))
                .isInstanceOf(CodeGenerationException.class);

        verify(codeGenerator, times(5)).generate();
        verify(shortUrlRepository, never()).saveAndFlush(any());
    }

    @Test
    void throwsAliasAlreadyTakenExceptionWhenAliasExists() {
        when(shortUrlRepository.existsByCode("my-alias")).thenReturn(true);

        assertThatThrownBy(() -> service.create("https://example.com", "my-alias", null))
                .isInstanceOf(AliasAlreadyTakenException.class);

        verify(shortUrlRepository, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ftp://example.com/file",
            "http://localhost/path",
            "http://10.0.0.5/",
            "http://172.16.5.4/",
            "http://192.168.1.1/"
    })
    void rejectsInvalidUrlVariants(String invalidUrl) {
        assertThatThrownBy(() -> service.create(invalidUrl, null, null)).isInstanceOf(InvalidUrlException.class);

        verifyNoInteractions(shortUrlRepository);
    }

    @Test
    void rejectsUrlExceedingMaxLength() {
        String tooLong = "https://example.com/" + "a".repeat(2048);

        assertThatThrownBy(() -> service.create(tooLong, null, null)).isInstanceOf(InvalidUrlException.class);

        verifyNoInteractions(shortUrlRepository);
    }

    @Test
    void throwsInvalidExpiryExceptionWhenExpiresAtInPast() {
        Instant past = fixedNow.minusSeconds(60);

        assertThatThrownBy(() -> service.create("https://example.com", null, past))
                .isInstanceOf(InvalidExpiryException.class);

        verifyNoInteractions(shortUrlRepository);
    }

    @Test
    void resolveReturnsOriginalUrlForActiveLink() {
        ShortUrl shortUrl = new ShortUrl("abc1234", "https://example.com", fixedNow.minusSeconds(10), null);
        when(shortUrlRepository.findByCodeAndDeletedFalse("abc1234")).thenReturn(Optional.of(shortUrl));

        String result = service.resolve("abc1234");

        assertThat(result).isEqualTo("https://example.com");
    }

    @Test
    void resolveThrowsShortUrlExpiredExceptionForExpiredLink() {
        Instant expiry = fixedNow.minusSeconds(1);
        ShortUrl shortUrl = new ShortUrl("abc1234", "https://example.com", fixedNow.minusSeconds(100), expiry);
        when(shortUrlRepository.findByCodeAndDeletedFalse("abc1234")).thenReturn(Optional.of(shortUrl));

        assertThatThrownBy(() -> service.resolve("abc1234")).isInstanceOf(ShortUrlExpiredException.class);
    }

    @Test
    void resolveThrowsShortUrlNotFoundExceptionWhenMissingOrDeleted() {
        when(shortUrlRepository.findByCodeAndDeletedFalse("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.resolve("missing")).isInstanceOf(ShortUrlNotFoundException.class);
    }

    @Test
    void deleteMarksShortUrlAsDeleted() {
        ShortUrl shortUrl = new ShortUrl("abc1234", "https://example.com", fixedNow, null);
        when(shortUrlRepository.findByCodeAndDeletedFalse("abc1234")).thenReturn(Optional.of(shortUrl));

        service.delete("abc1234");

        assertThat(shortUrl.isDeleted()).isTrue();
    }

    @Test
    void deleteThrowsShortUrlNotFoundExceptionWhenMissing() {
        when(shortUrlRepository.findByCodeAndDeletedFalse("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.delete("missing")).isInstanceOf(ShortUrlNotFoundException.class);
    }

    @Test
    void translatesConcurrentAliasInsertIntoAliasAlreadyTaken() {
        when(shortUrlRepository.existsByCode("my-alias")).thenReturn(false);
        when(shortUrlRepository.saveAndFlush(any(ShortUrl.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate"));

        assertThatThrownBy(() -> service.create("https://example.com", "my-alias", null))
                .isInstanceOf(AliasAlreadyTakenException.class);
    }

    @Test
    void translatesConcurrentGeneratedCodeInsertIntoCodeGenerationException() {
        when(codeGenerator.generate()).thenReturn("abc1234");
        when(shortUrlRepository.existsByCode("abc1234")).thenReturn(false);
        when(shortUrlRepository.saveAndFlush(any(ShortUrl.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate"));

        assertThatThrownBy(() -> service.create("https://example.com", null, null))
                .isInstanceOf(CodeGenerationException.class);
    }
}
