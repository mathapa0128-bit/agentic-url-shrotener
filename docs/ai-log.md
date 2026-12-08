# AI Usage Log

Where AI assistance was used, what I reviewed, and what I changed or rejected.

## Entries

- 2026-12-08: Generated copilot-instructions.md with Copilot. Reviewed it, relaxed the
  "every public class" test rule, and added testing, persistence, and orchestration rules.

- 2026-12-08: Merged new dependencies into the pom; caught and removed a leftover duplicate
  <dependencies> block that would have broken the build.

- 2026-12-08: Design decisions for ShortUrl: soft delete (keeps click history and audit trail, and a
  code can't be reused for a different URL); expiresAt nullable, null means never expires; unique
  index on code is the real uniqueness guarantee; custom aliases allowed in the same column (single
  redirect lookup path), validated 3-30 chars [A-Za-z0-9_-] with reserved words rejected.

- 2026-12-08: Generated entity/repo/migration/tests with Copilot. Reviewed: entity had no way to
  soft-delete (Copilot used a JPQL update in the test to work around it), so I added markDeleted()
  and isExpiredAt(Instant), rewrote that test, and added a test that existsByCode counts
  soft-deleted codes. Deliberately did not add a click-count setter; will use an atomic UPDATE for
  analytics to avoid lost updates.

- 2026-12-08: Reviewed Copilot's ShortUrlService. Found a check-then-act race in create()
  (existsByCode then save): two concurrent requests could both pass the check and one would hit the
  unique index, surfacing as a 500. Fixed with saveAndFlush + translating
  DataIntegrityViolationException (alias -> AliasAlreadyTakenException, generated code ->
  CodeGenerationException). For generated codes I chose "client retries" over in-transaction retry:
  collision odds are negligible with 62^7 codes, and a failed flush marks the transaction
  rollback-only.

- 2026-12-08: After the saveAndFlush change, 3 tests failed with NPE because they still stubbed
  save(). I fixed them in two passes (missed two on the first pass), then searched the test file
  for ".save(" to confirm no leftovers. Updated the never().save verifications, which would have
  passed vacuously. Added two tests for the concurrent-insert translation and a ShortUrlTest
  covering the expiry boundary (expired exactly at expiresAt). Final: all tests green.

- 2026-12-08: API decisions: 302 (not 301) for redirects so browsers don't cache them, which would
  undercount analytics and make delete/expiry ineffective; all errors as RFC 7807 ProblemDetail with
  no internal messages leaked; 404 missing/deleted, 410 expired, 409 alias taken, 503 code
  generation failed (client retries), 400 validation.

- 2026-12-08: Reviewed Copilot's controller/handler. Boot 4 imports were correct. Found: the
  catch-all Exception handler would turn Spring's own 404/405 into 500s; fixed by delegating
  ErrorResponse exceptions to their own status, with two tests. Smoke-tested create -> redirect
  against the running app.
