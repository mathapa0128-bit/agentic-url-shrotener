package com.manoj.urlshortener.orchestration.scenarios;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(60)
class ScenarioMainTest {

	private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
	private final PrintStream out = new PrintStream(buffer, true, StandardCharsets.UTF_8);

	@Test
	void runsEveryScenarioByDefaultAndSucceeds() {
		int exit = ScenarioMain.run(new String[0], out);

		assertThat(exit).isZero();
		assertThat(output()).contains("Scenario 1: greenfield").contains("Scenario 2: brownfield")
				.contains("Scenario 3: ambiguous");
	}

	@Test
	void runsOneScenarioAndWritesItsFiles(@TempDir Path dir) {
		int exit = ScenarioMain.run(new String[] { "greenfield", dir.toString() }, out);

		assertThat(exit).isZero();
		assertThat(output()).contains("Scenario 1: greenfield").doesNotContain("Scenario 2");
		assertThat(dir.resolve("greenfield-summary.md")).exists();
		assertThat(dir.resolve("greenfield-audit.json")).exists();
		assertThat(dir.resolve("greenfield-metrics.json")).exists();
	}

	@Test
	void rejectsAnUnknownScenarioWithUsageAndExitCodeTwo() {
		assertThat(ScenarioMain.run(new String[] { "nope" }, out)).isEqualTo(2);
		assertThat(output()).contains("Usage:");
		assertThat(ScenarioMain.run(new String[] { "all", "x", "y" }, out)).isEqualTo(2);
	}

	private String output() {
		return buffer.toString(StandardCharsets.UTF_8);
	}
}
