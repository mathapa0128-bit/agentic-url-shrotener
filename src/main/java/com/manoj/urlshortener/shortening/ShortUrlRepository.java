package com.manoj.urlshortener.shortening;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ShortUrlRepository extends JpaRepository<ShortUrl, Long> {

	Optional<ShortUrl> findByCodeAndDeletedFalse(String code);

	boolean existsByCode(String code);

	@Modifying
	@Query("update ShortUrl s set s.clickCount = s.clickCount + 1 where s.code = :code and s.deleted = false")
	int incrementClickCount(@Param("code") String code);
}
