package com.manoj.urlshortener.shortening;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CodeGeneratorTest {

	@Test
	void generatesCodeOfConfiguredLength() {
		CodeGenerator generator = new CodeGenerator(7);

		String code = generator.generate();

		assertThat(code).hasSize(7);
		assertThat(code).matches("[0-9A-Za-z]{7}");
	}

	@Test
	void supportsDifferentLengths() {
		CodeGenerator generator = new CodeGenerator(12);

		assertThat(generator.generate()).hasSize(12);
	}

	@Test
	void generatesDifferentCodesAcrossCalls() {
		CodeGenerator generator = new CodeGenerator(7);

		Set<String> codes = new HashSet<>();
		for (int i = 0; i < 50; i++) {
			codes.add(generator.generate());
		}

		// Statistically, 50 random 7-char Base62 codes should practically never collide.
		assertThat(codes).hasSizeGreaterThan(45);
	}

	@Test
	void rejectsNonPositiveLength() {
		assertThatThrownBy(() -> new CodeGenerator(0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new CodeGenerator(-1)).isInstanceOf(IllegalArgumentException.class);
	}
}
