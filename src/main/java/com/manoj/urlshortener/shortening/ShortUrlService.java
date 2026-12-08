package com.manoj.urlshortener.shortening;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

@Service
public class ShortUrlService {

    private static final int MAX_CODE_GENERATION_ATTEMPTS = 5;

    private final ShortUrlRepository shortUrlRepository;
    private final CodeGenerator codeGenerator;
    private final UrlValidator urlValidator;
    private final Clock clock;

    public ShortUrlService(ShortUrlRepository shortUrlRepository, CodeGenerator codeGenerator,
                           UrlValidator urlValidator, Clock clock) {
        this.shortUrlRepository = shortUrlRepository;
        this.codeGenerator = codeGenerator;
        this.urlValidator = urlValidator;
        this.clock = clock;
    }

    @Transactional
    public ShortUrl create(String originalUrl, String customAlias, Instant expiresAt) {
        urlValidator.validateUrl(originalUrl);

        Instant now = clock.instant();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new InvalidExpiryException("expiresAt must be in the future: " + expiresAt);
        }

        boolean customAliasRequested = customAlias != null && !customAlias.isBlank();
        String code = customAliasRequested ? reserveAlias(customAlias) : generateUniqueCode();

        try {
            return shortUrlRepository.saveAndFlush(new ShortUrl(code, originalUrl, now, expiresAt));
        } catch (DataIntegrityViolationException e) {
            if (customAliasRequested) {
                throw new AliasAlreadyTakenException("Alias already taken: " + code);
            }
            throw new CodeGenerationException("Concurrent code collision, please retry");
        }
    }

    @Transactional(readOnly = true)
    public String resolve(String code) {
        ShortUrl shortUrl = findActive(code);
        if (shortUrl.isExpiredAt(clock.instant())) {
            throw new ShortUrlExpiredException("Short URL has expired: " + code);
        }
        return shortUrl.getOriginalUrl();
    }

    @Transactional
    public void delete(String code) {
        findActive(code).markDeleted();
    }

    private ShortUrl findActive(String code) {
        return shortUrlRepository.findByCodeAndDeletedFalse(code)
                .orElseThrow(() -> new ShortUrlNotFoundException("Short URL not found: " + code));
    }

    private String reserveAlias(String customAlias) {
        urlValidator.validateAlias(customAlias);
        if (shortUrlRepository.existsByCode(customAlias)) {
            throw new AliasAlreadyTakenException("Alias already taken: " + customAlias);
        }
        return customAlias;
    }

    private String generateUniqueCode() {
        for (int attempt = 0; attempt < MAX_CODE_GENERATION_ATTEMPTS; attempt++) {
            String candidate = codeGenerator.generate();
            if (!shortUrlRepository.existsByCode(candidate)) {
                return candidate;
            }
        }
        throw new CodeGenerationException(
                "Unable to generate a unique code after " + MAX_CODE_GENERATION_ATTEMPTS + " attempts");
    }
}
