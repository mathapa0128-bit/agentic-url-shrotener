package com.manoj.urlshortener.orchestration.policy;

import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.audit.AuditSink;
import com.manoj.urlshortener.orchestration.audit.InMemoryAuditLog;
import com.manoj.urlshortener.orchestration.workspace.Workspace;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyEngineTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

	private final InMemoryAuditLog log = new InMemoryAuditLog(CLOCK);

	private PolicyEngine standardEngine(AuditSink sink) {
		return new PolicyEngine(PolicyEngine.standardRules(List.of("src/", "docs/", "pom.xml"),
				List.of("pom.xml", "src/main/resources/db/migration/"),
				Set.of("org.springframework.boot:spring-boot-starter-web")), sink);
	}

	private static PolicyRule fixedRule(String name, PolicyDecision decision) {
		return new PolicyRule() {
			@Override
			public String name() {
				return name;
			}

			@Override
			public PolicyDecision evaluate(ChangeRequest request) {
				return decision;
			}
		};
	}

	@Test
	void cleanWriteInsideAllowedPathsIsAllowedAndAudited() {
		PolicyDecision decision = standardEngine(log).decide("run-1", "node-1",
				ChangeRequest.write("src/main/A.java", "class A {}"));

		assertThat(decision.isAllowed()).isTrue();
		List<AuditEvent> events = log.events("run-1");
		assertThat(events).hasSize(1);
		assertThat(events.get(0).type()).isEqualTo(AuditEventType.POLICY_DECISION);
		assertThat(events.get(0).nodeId()).isEqualTo("node-1");
		assertThat(events.get(0).details()).containsEntry("outcome", "ALLOW").containsEntry("path",
				"src/main/A.java");
	}

	@Test
	void denyBeatsRequireApprovalWhateverTheRuleOrder() {
		PolicyRule approval = fixedRule("a", PolicyDecision.requireApproval("a", "needs a human"));
		PolicyRule denial = fixedRule("d", PolicyDecision.deny("d", "never"));

		PolicyDecision first = new PolicyEngine(List.of(approval, denial), log).decide("run-1", null,
				ChangeRequest.write("a.txt", "x"));
		PolicyDecision second = new PolicyEngine(List.of(denial, approval), log).decide("run-1", null,
				ChangeRequest.write("a.txt", "x"));

		assertThat(first.rule()).isEqualTo("d");
		assertThat(second.rule()).isEqualTo("d");
	}

	@Test
	void protectedFileNeedsApprovalWhileSecretsAreDeniedEvenInProtectedFiles() {
		PolicyEngine engine = standardEngine(log);
		String pom = "<project><dependencies><dependency><groupId>org.springframework.boot</groupId>"
				+ "<artifactId>spring-boot-starter-web</artifactId></dependency></dependencies></project>";

		assertThat(engine.decide("run-1", null, ChangeRequest.write("pom.xml", pom)).outcome())
				.isEqualTo(PolicyOutcome.REQUIRE_APPROVAL);
		assertThat(engine.decide("run-1", null, ChangeRequest.write("pom.xml", pom + "k=AKIAABCDEFGHIJKLMNOP"))
				.outcome()).isEqualTo(PolicyOutcome.DENY);
	}

	@Test
	void aRuleThatThrowsCountsAsADenial() {
		PolicyRule broken = new PolicyRule() {
			@Override
			public String name() {
				return "broken";
			}

			@Override
			public PolicyDecision evaluate(ChangeRequest request) {
				throw new IllegalStateException("boom");
			}
		};

		PolicyDecision decision = new PolicyEngine(List.of(broken), log).decide("run-1", null,
				ChangeRequest.write("a.txt", "x"));

		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(decision.rule()).isEqualTo("broken");
	}

	@Test
	void aDecisionThatCannotBeAuditedBecomesADenial() {
		AuditSink broken = new AuditSink() {
			@Override
			public AuditEvent record(String runId, String nodeId, AuditEventType type, String actor,
					Map<String, String> details) {
				throw new IllegalStateException("store down");
			}

			@Override
			public String headHash(String runId) {
				return "0".repeat(64);
			}
		};

		PolicyDecision decision = standardEngine(broken).decide("run-1", null,
				ChangeRequest.write("src/A.java", "class A {}"));

		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(decision.rule()).isEqualTo("audit-unavailable");
	}

	@Test
	void auditedDecisionNeverContainsTheSecretThatTriggeredIt() {
		String secret = "AKIAABCDEFGHIJKLMNOP";

		standardEngine(log).decide("run-1", null, ChangeRequest.write("src/A.java", "k=" + secret));

		assertThat(log.events("run-1").get(0).details().toString()).doesNotContain(secret);
	}

	@Test
	void guardedWorkspaceAppliesAllowedChangesOnly() {
		Workspace workspace = new Workspace(10, 1000);
		GuardedWorkspace guarded = new GuardedWorkspace(workspace, standardEngine(log));

		assertThat(guarded.write("run-1", "n", "src/A.java", "class A {}").isAllowed()).isTrue();
		assertThat(guarded.write("run-1", "n", "../escape.txt", "x").outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(guarded.write("run-1", "n", "src/B.java", "pw=AKIAABCDEFGHIJKLMNOP").outcome())
				.isEqualTo(PolicyOutcome.DENY);
		assertThat(guarded.write("run-1", "n", "pom.xml", "<project/>").outcome())
				.isEqualTo(PolicyOutcome.REQUIRE_APPROVAL);

		assertThat(workspace.paths()).containsExactly("src/A.java");
		assertThat(log.events("run-1")).hasSize(4);
	}

	@Test
	void guardedDeleteIsAlsoDecidedFirst() {
		Workspace workspace = new Workspace(10, 1000);
		workspace.write("src/A.java", "a");
		workspace.write("pom.xml", "p");
		GuardedWorkspace guarded = new GuardedWorkspace(workspace, standardEngine(log));

		assertThat(guarded.delete("run-1", "n", "pom.xml").outcome()).isEqualTo(PolicyOutcome.REQUIRE_APPROVAL);
		assertThat(guarded.delete("run-1", "n", "src/A.java").isAllowed()).isTrue();

		assertThat(workspace.paths()).containsExactly("pom.xml");
	}

	@Test
	void workspaceLimitBecomesAnAuditedDenial() {
		Workspace workspace = new Workspace(1, 1000);
		GuardedWorkspace guarded = new GuardedWorkspace(workspace, standardEngine(log));
		guarded.write("run-1", "n", "src/A.java", "a");

		PolicyDecision decision = guarded.write("run-1", "n", "src/B.java", "b");

		assertThat(decision.outcome()).isEqualTo(PolicyOutcome.DENY);
		assertThat(decision.rule()).isEqualTo("workspace-limit");
		assertThat(log.events("run-1")).hasSize(3);
	}

	@Test
	void withoutASafePathRuleTheWorkspaceStillStopsAnUnsafePath() {
		Workspace workspace = new Workspace(10, 1000);
		GuardedWorkspace guarded = new GuardedWorkspace(workspace, new PolicyEngine(List.of(), log));

		PolicyDecision decision = guarded.write("run-1", "n", "../x", "data");

		assertThat(decision.rule()).isEqualTo("workspace-path");
		assertThat(workspace.paths()).isEmpty();
	}
}
