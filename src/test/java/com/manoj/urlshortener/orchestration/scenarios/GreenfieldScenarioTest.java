package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.audit.AuditEventType;
import com.manoj.urlshortener.orchestration.engine.RunStatus;
import com.manoj.urlshortener.orchestration.model.NodeState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the greenfield scenario and checks it against the copies saved in {@code docs/scenarios}. To
 * refresh those copies after an intended change, run this test with {@code -Dscenarios.update=true}.
 */
@Timeout(30)
class GreenfieldScenarioTest {

	private static final Path DIR = Path.of("docs", "scenarios");

	@Test
	void greenfieldDeliversRetriesTheCoderAndWaitsForTheReleaseApproval() {
		ScenarioResult result = GreenfieldScenario.run();

		assertThat(result.report().status()).isEqualTo(RunStatus.SUCCEEDED);
		assertThat(result.report().finalStates().values()).containsOnly(NodeState.SUCCEEDED);
		assertThat(result.metrics().retries()).isEqualTo(1);
		assertThat(result.metrics().recoveredNodes()).isEqualTo(1);
		assertThat(result.metrics().approvalDecisions()).containsEntry("APPROVE", 1);
		assertThat(result.metrics().auditVerified()).isTrue();
		assertThat(result.workspaceFiles().keySet()).contains(GreenfieldScenario.RELEASE, GreenfieldScenario.SERVICE);
		assertThat(result.events().stream().filter(e -> e.type() == AuditEventType.APPROVAL_DECISION))
				.allMatch(e -> e.actor().equals(ApprovalAutopilot.NAME));
	}

	@Test
	void savedFilesMatchTheScenarioOutput() throws IOException {
		ScenarioResult result = GreenfieldScenario.run();

		if (System.getProperty("scenarios.update") != null) {
			ScenarioReportWriter.write(DIR, result);
			return;
		}
		assertSame("greenfield-audit.json", ScenarioReportWriter.auditJson(result));
		assertSame("greenfield-metrics.json", ScenarioReportWriter.metricsJson(result));
		assertSame("greenfield-summary.md", ScenarioReportWriter.summaryMarkdown(result));
	}

	private static void assertSame(String fileName, String generated) throws IOException {
		Path file = DIR.resolve(fileName);
		assertThat(file).as("saved file " + file + " (create it with -Dscenarios.update=true)").exists();
		String saved = Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
		assertThat(saved).as(fileName + " differs from a fresh run; refresh with -Dscenarios.update=true")
				.isEqualTo(generated);
	}
}
