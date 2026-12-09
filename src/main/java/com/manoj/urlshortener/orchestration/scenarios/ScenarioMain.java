package com.manoj.urlshortener.orchestration.scenarios;

import com.manoj.urlshortener.orchestration.engine.RunStatus;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Runs the scenarios from the command line without Spring or a database and prints each readable
 * summary. Usage: {@code ScenarioMain [greenfield|brownfield|ambiguous|all] [outputDirectory]}. With an
 * output directory it also writes the audit, metrics and summary files there. The exit code is 0 when
 * every selected scenario succeeded with a verified audit trail, 1 when one did not, and 2 for bad
 * arguments.
 */
public final class ScenarioMain {

	private static final Map<String, Supplier<ScenarioResult>> SCENARIOS = scenarios();

	private ScenarioMain() {
	}

	public static void main(String[] args) {
		PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
		System.exit(run(args, out));
	}

	static int run(String[] args, PrintStream out) {
		if (args.length > 2) {
			return usage(out);
		}
		String which = args.length > 0 ? args[0] : "all";
		Path outputDirectory = args.length > 1 ? Path.of(args[1]) : null;
		List<String> names = which.equals("all") ? List.copyOf(SCENARIOS.keySet())
				: SCENARIOS.containsKey(which) ? List.of(which) : null;
		if (names == null) {
			return usage(out);
		}
		boolean allGood = true;
		for (String name : names) {
			ScenarioResult result = SCENARIOS.get(name).get();
			out.println(ScenarioReportWriter.summaryMarkdown(result));
			if (outputDirectory != null) {
				try {
					ScenarioReportWriter.write(outputDirectory, result);
				}
				catch (IOException e) {
					out.println("Could not write files for " + name + ": " + e.getMessage());
					return 1;
				}
			}
			allGood &= result.report().status() == RunStatus.SUCCEEDED && result.metrics().auditVerified();
		}
		if (outputDirectory != null) {
			out.println("Files written to " + outputDirectory.toAbsolutePath());
		}
		return allGood ? 0 : 1;
	}

	private static int usage(PrintStream out) {
		out.println("Usage: ScenarioMain [" + String.join("|", SCENARIOS.keySet()) + "|all] [outputDirectory]");
		return 2;
	}

	private static Map<String, Supplier<ScenarioResult>> scenarios() {
		Map<String, Supplier<ScenarioResult>> map = new LinkedHashMap<>();
		map.put(GreenfieldScenario.NAME, GreenfieldScenario::run);
		map.put(BrownfieldScenario.NAME, BrownfieldScenario::run);
		map.put(AmbiguousScenario.NAME, AmbiguousScenario::run);
		return java.util.Collections.unmodifiableMap(map);
	}
}
