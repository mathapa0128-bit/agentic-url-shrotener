package com.manoj.urlshortener.orchestration.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PolicyRulesTest {

	@ParameterizedTest
	@ValueSource(strings = { "../x", "/etc/passwd", "a/../b", "a\\b", "" })
	void safePathRuleDeniesUnsafePaths(String path) {
		assertThat(new SafePathRule().evaluate(ChangeRequest.write(path, "x")).outcome())
				.isEqualTo(PolicyOutcome.DENY);
	}

	@Test
	void safePathRuleAllowsNormalPathsAndDeniesNull() {
		assertThat(new SafePathRule().evaluate(ChangeRequest.write("src/A.java", "x")).isAllowed()).isTrue();
		assertThat(new SafePathRule().evaluate(ChangeRequest.write(null, "x")).outcome())
				.isEqualTo(PolicyOutcome.DENY);
	}

	@Test
	void allowedPathRuleMatchesDirectoriesAndExactFilesIgnoringCase() {
		AllowedPathRule rule = new AllowedPathRule(List.of("src/", "pom.xml"));

		assertThat(rule.evaluate(ChangeRequest.write("src/main/A.java", "x")).isAllowed()).isTrue();
		assertThat(rule.evaluate(ChangeRequest.write("SRC/main/A.java", "x")).isAllowed()).isTrue();
		assertThat(rule.evaluate(ChangeRequest.write("pom.xml", "x")).isAllowed()).isTrue();
		assertThat(rule.evaluate(ChangeRequest.write("pom.xml.bak", "x")).outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(rule.evaluate(ChangeRequest.write("srcx/A.java", "x")).outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(rule.evaluate(ChangeRequest.write("etc/x", "x")).outcome()).isEqualTo(PolicyOutcome.DENY);
	}

	@Test
	void allowedPathRuleNeedsAtLeastOnePattern() {
		assertThatThrownBy(() -> new AllowedPathRule(List.of())).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void protectedPathRuleRequiresApprovalNotDenial() {
		ProtectedPathRule rule = new ProtectedPathRule(List.of("pom.xml", ".github/"));

		assertThat(rule.evaluate(ChangeRequest.write("POM.xml", "x")).outcome())
				.isEqualTo(PolicyOutcome.REQUIRE_APPROVAL);
		assertThat(rule.evaluate(ChangeRequest.delete(".github/workflows/ci.yml")).outcome())
				.isEqualTo(PolicyOutcome.REQUIRE_APPROVAL);
		assertThat(rule.evaluate(ChangeRequest.write("src/A.java", "x")).isAllowed()).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "key=AKIAABCDEFGHIJKLMNOP", "-----BEGIN RSA PRIVATE KEY-----",
			"-----BEGIN PRIVATE KEY-----", "ghp_abcdefghijklmnopqrstuvwxyz0123456789",
			"String password = \"hunter2hunter2\";", "apiKey: 'abcd1234efgh'", "db.password=supersecret1" })
	void noSecretsRuleDeniesCommonCredentialShapes(String content) {
		PolicyDecision decision = new NoSecretsRule().evaluate(ChangeRequest.write("src/A.java", content));

		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
	}

	@ParameterizedTest
	@ValueSource(strings = { "String token = request.getToken();", "password: ${DB_PASSWORD}",
			"class PasswordEncoder {}", "int x = 1;", "secret=short" })
	void noSecretsRuleAllowsOrdinaryCode(String content) {
		assertThat(new NoSecretsRule().evaluate(ChangeRequest.write("src/A.java", content)).isAllowed()).isTrue();
	}

	@Test
	void noSecretsReasonNeverContainsTheSecret() {
		String secret = "AKIAABCDEFGHIJKLMNOP";

		PolicyDecision decision = new NoSecretsRule().evaluate(ChangeRequest.write("a.txt", "k=" + secret));

		assertThat(decision.reason()).doesNotContain(secret);
		assertThat(decision.reason()).contains("AWS access key");
	}

	@Test
	void noSecretsIgnoresDeletes() {
		assertThat(new NoSecretsRule().evaluate(ChangeRequest.delete("a.txt")).isAllowed()).isTrue();
	}

	private static final String POM = """
			<project><dependencies>
			<dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-web</artifactId></dependency>
			%s
			</dependencies></project>
			""";

	@Test
	void dependencyRuleAllowsListedAndDeniesUnlistedDependencies() {
		DependencyAllowlistRule rule = new DependencyAllowlistRule(
				Set.of("org.springframework.boot:spring-boot-starter-web"));
		String ok = POM.formatted("");
		String bad = POM.formatted(
				"<dependency><groupId>evil.org</groupId><artifactId>miner</artifactId></dependency>");

		assertThat(rule.evaluate(ChangeRequest.write("pom.xml", ok)).isAllowed()).isTrue();
		PolicyDecision denied = rule.evaluate(ChangeRequest.write("pom.xml", bad));
		assertThat(denied.outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(denied.reason()).contains("evil.org:miner");
	}

	@Test
	void dependencyRuleDeniesBlocksItCannotParseAndIgnoresOtherFiles() {
		DependencyAllowlistRule rule = new DependencyAllowlistRule(Set.of());
		String odd = "<dependency><artifactId>a</artifactId><groupId>g</groupId></dependency>";

		assertThat(rule.evaluate(ChangeRequest.write("pom.xml", odd)).outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(rule.evaluate(ChangeRequest.write("sub/pom.xml", odd)).outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(rule.evaluate(ChangeRequest.write("notes.md", odd)).isAllowed()).isTrue();
		assertThat(rule.evaluate(ChangeRequest.delete("pom.xml")).isAllowed()).isTrue();
	}

	@Test
	void changeRequestRulesAndDecisionValidateTheirInputs() {
		assertThatThrownBy(() -> new ChangeRequest(ChangeRequest.Kind.WRITE, "a", null))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ChangeRequest(ChangeRequest.Kind.DELETE, "a", "x"))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> PolicyDecision.deny(" ", "why")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> PolicyDecision.deny("rule", "")).isInstanceOf(IllegalArgumentException.class);
	}
}
