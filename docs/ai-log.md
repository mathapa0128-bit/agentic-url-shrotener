# AI Usage Log

Where AI assistance was used, what I reviewed, and what I changed or rejected.

## Entries
- (12/08/26) Generated copilot-instructions.md with Copilot. Reviewed it, relaxed the
  "every public class" test rule, and added testing, persistence, and orchestration rules.
- (12/08/26) Merged new dependencies into the pom; caught and removed a leftover duplicate <dependencies> block that would have broken the build.
- (12/08/26) Generated entity/repo/migration/tests with Copilot. Reviewed: entity had no way to soft-delete (Copilot used a JPQL update in the test to work around it), so I added markDeleted() and isExpiredAt(Instant), rewrote that test, and added a test that existsByCode counts soft-deleted codes. Deliberately did not add a click-count setter; will use an atomic UPDATE for analytics to avoid lost updates.
