package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.audit.AuditEvent;
import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.engine.AttemptRecord;
import com.manoj.urlshortener.orchestration.engine.NodeOutcome;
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
 * Runs the brownfield scenario and checks its facts. Its documentation and code branches run on two
 * threads, so the order of audit events, and with it the hash chain, can differ between runs. This
 * test therefore checks what must always be true, not the bytes. The saved copies in
 * {@code docs/scenarios} are one sample run; refresh them with {@code -Dscenarios.update=true}.
 */
@Timeout(30)
class BrownfieldScenarioTest {

	private static final Path DIR = Path.of("docs", "scenarios");

	@RepeatedTest(10)
	void aRegressionIsCaughtAndNeverPublishedAndTheFallbackFixesIt() {
		ScenarioResult result = BrownfieldScenario.run();

		assertThat(result.report().status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(result.report().finalStates().values()).containsOnly(NodeState.SUCCEEDED);

		NodeOutcome code = result.report().outcomes().get("code");
		List<AttemptRecord> attempts = code.attempts();
		assertThat(attempts).hasSize(2);
		assertThat(attempts.get(0).agentName()).isEqualTo("careless-coder");
		assertThat(attempts.get(0).succeeded()).isFalse();
		assertThat(attempts.get(0).failureReason()).contains("regression").contains("resolve");
		assertThat(attempts.get(1).agentName()).isEqualTo("careful-coder");
		assertThat(attempts.get(1).usedFallback()).isTrue();
		assertThat(attempts.get(1).succeeded()).isTrue();

		String service = result.workspaceFiles().get(BrownfieldScenario.SERVICE);
		assertThat(service).contains("String shorten(").contains("String resolve(").contains("int clicks(");
		assertThat(result.workspaceFiles()).containsEntry(BrownfieldScenario.TEST,
				"class ShortUrlServiceTest { /* covers shorten and resolve */ }\n");
		assertThat(result.workspaceFiles().keySet()).contains(BrownfieldScenario.DOCS, BrownfieldScenario.RELEASE);

		assertThat(result.metrics().fallbackAttempts()).isEqualTo(1);
		assertThat(result.metrics().recoveredNodes()).isEqualTo(1);
		assertThat(result.metrics().approvalDecisions()).containsEntry("APPROVE", 1);
		assertThat(result.metrics().auditVerified()).isTrue();
	}

	@RepeatedTest(10)
	void theReleaseStartsOnlyAfterBothBranchesHaveFinished() {
		ScenarioResult result = BrownfieldScenario.run();

		long deployStarted = sequenceOf(result, "deploy", "READY -> RUNNING");
		assertThat(sequenceOf(result, "review", "RUNNING -> SUCCEEDED")).isLessThan(deployStarted);
		assertThat(sequenceOf(result, "docs", "RUNNING -> SUCCEEDED")).isLessThan(deployStarted);
		assertThat(sequenceOf(result, "code", "RUNNING -> SUCCEEDED")).isLessThan(
				sequenceOf(result, "test", "READY -> RUNNING"));
	}

	@Test
	void savedFilesExist() throws IOException {
		ScenarioResult result = BrownfieldScenario.run();

		if (System.getProperty("scenarios.update") != null) {
			ScenarioReportWriter.write(DIR, result);
			return;
		}
		for (String file : List.of("brownfield-audit.json", "brownfield-metrics.json", "brownfield-summary.md")) {
			assertThat(DIR.resolve(file)).as("saved file " + file + " (create it with -Dscenarios.update=true)")
					.exists();
		}
		assertThat(Files.readString(DIR.resolve("brownfield-summary.md"))).contains(result.title());
	}

	private static long sequenceOf(ScenarioResult result, String nodeId, String transition) {
		return result.events().stream()
				.filter(e -> e.type() == AuditEventType.NODE_TRANSITION && nodeId.equals(e.nodeId())
						&& transition.equals(describe(e)))
				.mapToLong(AuditEvent::sequence).max()
				.orElseThrow(() -> new AssertionError("no transition '" + transition + "' for " + nodeId));
	}

	private static String describe(AuditEvent e) {
		return e.details().get("from") + " -> " + e.details().get("to");
	}
}
