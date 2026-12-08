# Copilot Instructions

Interview project: (1) a URL shortener service and (2) an agentic SDLC
orchestration engine (requirements -> reviewable code, with human approval
gates, audit trail, analytics).

## Stack
Java 17, Spring Boot 4.1.3 (Spring Framework 7, Jackson 3), Maven.

## Build / Test / Run
Always use the Maven wrapper, never a system-installed `mvn`.
- Build: `.\mvnw.cmd clean verify`
- Test only: `.\mvnw.cmd test`
- Run: `.\mvnw.cmd spring-boot:run`

## Package layout
Base package: `com.manoj.urlshortener`.
Organize by feature, not by layer (e.g. `com.manoj.urlshortener.shortening`,
`com.manoj.urlshortener.redirect`, `com.manoj.urlshortener.analytics`,
`com.manoj.urlshortener.orchestration`), each with its own controller,
service, repository, and model classes as needed.

## Coding rules
- Constructor injection only — no field or setter `@Autowired`.
- No Lombok. Write plain Java (explicit constructors/getters, or records).
- Use `record` for DTOs and events.
- Controllers contain no business logic; delegate to services.
- Every public class containing logic must have a corresponding unit test.

## Framework rules
- Use only Spring Boot 4 / Spring Framework 7 / Jackson 3 APIs.
- Do not use Spring Boot 2/3 idioms, deprecated APIs, or `javax.*` packages
  (use `jakarta.*`).

## Security rules
- Never put secrets (keys, passwords, tokens, connection strings) in code or
  config files; use externalized configuration/environment variables.
- Validate and sanitize all external input (request params, bodies, path
  variables) before use.

## Workflow rules
- Before generating code, explain the plan (what will change and why).
- Make small, focused changes — avoid unrelated refactors in the same step.

## Testing rules
- JUnit 5 + Mockito for unit tests; MockMvc for controller tests; Testcontainers for
  integration tests against Postgres.
- Test behavior and edge cases (invalid input, expiry, collisions, failures), not just
  the happy path. Do not assert on implementation details.

## Persistence and API rules
- Schema changes only through Flyway migrations. Never use `spring.jpa.hibernate.ddl-auto=update`.
- Return errors as RFC 7807 `ProblemDetail`; never leak stack traces or internal messages.
- Never log secrets or full user-supplied URLs at INFO level.

## Orchestration rules
- Agents never write outside the designated workspace and never bypass the policy engine.
- Every state transition and agent decision must be recorded in the audit log.