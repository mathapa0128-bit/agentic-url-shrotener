package com.manoj.urlshortener.shortening;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ShortUrlRepository extends JpaRepository<ShortUrl, Long> {

	Optional<ShortUrl> findByCodeAndDeletedFalse(String code);

	boolean existsByCode(String code);
}
