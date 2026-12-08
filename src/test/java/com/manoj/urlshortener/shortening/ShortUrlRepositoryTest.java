package com.manoj.urlshortener.shortening;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
class ShortUrlRepositoryTest {

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private ShortUrlRepository shortUrlRepository;

    @Test
    void savesAndFindsByCode() {
        ShortUrl shortUrl = new ShortUrl("abc123", "https://example.com", Instant.now(), null);

        shortUrlRepository.save(shortUrl);
        entityManager.flush();
        entityManager.clear();

        Optional<ShortUrl> found = shortUrlRepository.findByCodeAndDeletedFalse("abc123");

        assertThat(found).isPresent();
        assertThat(found.get().getOriginalUrl()).isEqualTo("https://example.com");
    }

    @Test
    void softDeletedRowsAreNotReturnedByFindByCodeAndDeletedFalse() {
        ShortUrl shortUrl = new ShortUrl("deleted1", "https://example.com/deleted", Instant.now(), null);
        shortUrl.markDeleted();
        entityManager.persistAndFlush(shortUrl);
        entityManager.clear();

        assertThat(shortUrlRepository.findByCodeAndDeletedFalse("deleted1")).isEmpty();
    }

    @Test
    void duplicateCodeViolatesUniqueConstraint() {
        entityManager.persistAndFlush(new ShortUrl("dup123", "https://example.com/first", Instant.now(), null));

        assertThatThrownBy(() -> {
            shortUrlRepository.save(new ShortUrl("dup123", "https://example.com/second", Instant.now(), null));
            entityManager.flush();
        }).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void existsByCodeIncludesSoftDeletedRows() {
        ShortUrl shortUrl = new ShortUrl("gone1", "https://example.com/gone", Instant.now(), null);
        shortUrl.markDeleted();
        entityManager.persistAndFlush(shortUrl);

        assertThat(shortUrlRepository.existsByCode("gone1")).isTrue();
    }

    @Test
    void incrementClickCountIncreasesCountForActiveRow() {
        ShortUrl shortUrl = new ShortUrl("active1", "https://example.com/active", Instant.now(), null);
        entityManager.persistAndFlush(shortUrl);

        int updated = shortUrlRepository.incrementClickCount("active1");
        entityManager.flush();
        entityManager.clear();

        assertThat(updated).isEqualTo(1);
        assertThat(shortUrlRepository.findByCodeAndDeletedFalse("active1").orElseThrow().getClickCount())
                .isEqualTo(1L);
    }

    @Test
    void incrementClickCountDoesNotTouchSoftDeletedRows() {
        ShortUrl shortUrl = new ShortUrl("deleted2", "https://example.com/deleted", Instant.now(), null);
        shortUrl.markDeleted();
        Long id = entityManager.persistAndGetId(shortUrl, Long.class);
        entityManager.flush();

        int updated = shortUrlRepository.incrementClickCount("deleted2");
        entityManager.flush();
        entityManager.clear();

        assertThat(updated).isEqualTo(0);
        ShortUrl reloaded = entityManager.find(ShortUrl.class, id);
        assertThat(reloaded.getClickCount()).isEqualTo(0L);
    }
}
