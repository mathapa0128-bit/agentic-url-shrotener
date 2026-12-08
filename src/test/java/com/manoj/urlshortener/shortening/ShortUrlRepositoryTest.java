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
}
