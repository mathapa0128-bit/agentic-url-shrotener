package com.manoj.urlshortener.shortening;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;

public interface ClickEventRepository extends JpaRepository<ClickEvent, Long> {

	@Query("select max(c.clickedAt) from ClickEvent c where c.shortUrlId = :shortUrlId")
	Optional<Instant> findLastClickedAt(@Param("shortUrlId") Long shortUrlId);
}
