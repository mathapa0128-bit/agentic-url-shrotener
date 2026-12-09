package com.manoj.urlshortener.orchestration.scenarios;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class JsonOutTest {

	@Test
	void writesNestedDataWithStableKeyOrderAndTwoSpaceIndent() {
		Map<String, Object> root = new LinkedHashMap<>();
		root.put("b", 1);
		root.put("a", List.of("x", true));
		root.put("empty", Map.of());
		root.put("none", null);

		assertThat(JsonOut.toJson(root)).isEqualTo("{\n  \"b\": 1,\n  \"a\": [\n    \"x\",\n    true\n  ],\n"
				+ "  \"empty\": {},\n  \"none\": null\n}\n");
	}

	@Test
	void escapesQuotesBackslashesAndControlCharacters() {
		assertThat(JsonOut.toJson("say \"hi\"\\ \n\t\u0001")).isEqualTo("\"say \\\"hi\\\"\\\\ \\n\\t\\u0001\"\n");
	}

	@Test
	void numbersEnumsAndDurationsAreStable() {
		assertThat(JsonOut.toJson(0.5)).isEqualTo("0.5\n");
		assertThat(JsonOut.toJson(1.0 / 3.0)).isEqualTo("0.3333\n");
		assertThat(JsonOut.toJson(1.0)).isEqualTo("1\n");
		assertThat(JsonOut.toJson(Duration.ofSeconds(7))).isEqualTo("\"PT7S\"\n");
		assertThat(JsonOut.toJson(Thread.State.NEW)).isEqualTo("\"NEW\"\n");
		assertThat(JsonOut.toJson(List.of())).isEqualTo("[]\n");
	}
}
