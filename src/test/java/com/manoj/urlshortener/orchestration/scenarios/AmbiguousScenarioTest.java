package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.engine.RunStatus;
import com.manoj.urlshortener.orchestration.model.NodeState;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the ambiguous scenario and checks its facts. Whether the engine records a re-run of the plan
 * before or after the discarded design finishes depends on thread timing, so the hash chain is not the
 * same on every run and this test checks what must always be true. The saved copies in
 * {@code docs/scenarios} are one sample run; refresh them with {@code -Dscenarios.update=true}.
 */
@Timeout(30)
class AmbiguousScenarioTest {

	private static final Path DIR = Path.of("docs", "scenarios");

	@RepeatedTest(10)
	void aClarifiedRequirementIsReplannedAndAChangeRequestReachesTheCoder() {
		ScenarioResult result = AmbiguousScenario.run();

		assertThat(result.report().status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(result.report().finalStates().values()).containsOnly(NodeState.SUCCEEDED);
		assertThat(result.report().artifacts().get("requirements").content()).isEqualTo(AmbiguousScenario.CLARIFIED);
		assertThat(result.report().artifacts().get("plan").content()).contains("30 days");

		List<AuditEvent> replans = events(result, AuditEventType.REPLAN);
		AuditEvent applied = replans.stream().filter(e -> "APPLIED".equals(e.details().get("outcome")))
				.findFirst().orElseThrow();
		assertThat(applied.details()).containsEntry("reset", "plan").containsEntry("runningWillBeDiscarded", "design")
				.containsEntry("version", "2");
		assertThat(replans).filteredOn(e -> "REFUSED".equals(e.details().get("outcome"))).singleElement()
				.satisfies(e -> assertThat(e.details()).containsEntry("reason", "content unchanged"));
		assertThat(replans).filteredOn(e -> "RESET_AFTER_RUN".equals(e.details().get("outcome"))).hasSize(1);
		assertThat(result.metrics().replans()).isEqualTo(1);
		assertThat(result.metrics().replansRefused()).isEqualTo(1);

		List<AuditEvent> codeDecisions = events(result, AuditEventType.APPROVAL_DECISION).stream()
				.filter(e -> "code".equals(e.nodeId())).toList();
		assertThat(codeDecisions).extracting(e -> e.details().get("decision")).containsExactly("REQUEST_CHANGES",
				"APPROVE");
		assertThat(codeDecisions).extracting(AuditEvent::actor).containsOnly(ApprovalAutopilot.NAME);
		assertThat(applied.sequence()).isLessThan(codeDecisions.get(0).sequence());

		assertThat(result.workspaceFiles().get(AmbiguousScenario.SERVICE)).contains("30 days")
				.contains(AmbiguousScenario.CHANGE_REQUEST);
		assertThat(result.workspaceFiles()).containsKey(AmbiguousScenario.RELEASE);
		assertThat(result.metrics().approvalDecisions()).containsEntry("REQUEST_CHANGES", 1)
				.containsEntry("APPROVE", 2);
		assertThat(result.metrics().auditVerified()).isTrue();
	}

	@Test
	void savedFilesExist() throws IOException {
		ScenarioResult result = AmbiguousScenario.run();

		if (System.getProperty("scenarios.update") != null) {
			ScenarioReportWriter.write(DIR, result);
			return;
		}
		for (String file : List.of("ambiguous-audit.json", "ambiguous-metrics.json", "ambiguous-summary.md")) {
			assertThat(DIR.resolve(file)).as("saved file " + file + " (create it with -Dscenarios.update=true)")
					.exists();
		}
		assertThat(Files.readString(DIR.resolve("ambiguous-summary.md"))).contains(result.title());
	}

	private static List<AuditEvent> events(ScenarioResult result, AuditEventType type) {
		return result.events().stream().filter(e -> e.type() == type).toList();
	}
}
