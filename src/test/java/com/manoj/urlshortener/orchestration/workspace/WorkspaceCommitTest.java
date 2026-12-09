package com.manoj.urlshortener.orchestration.workspace;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceCommitTest {

	private final Workspace shared = new Workspace(3, 100);

	@Test
	void copyIsIndependentOfTheOriginal() {
		shared.write("a.txt", "1");

		Workspace copy = shared.copy();
		copy.write("b.txt", "2");
		shared.write("a.txt", "changed");

		assertThat(copy.read("a.txt")).contains("1");
		assertThat(shared.read("b.txt")).isEmpty();
	}

	@Test
	void replaceAllMakesTheFilesExactlyTheGivenOnes() {
		shared.write("a.txt", "1");

		shared.replaceAll(Map.of("b.txt", "2"));

		assertThat(shared.files()).containsOnlyKeys("b.txt");
	}

	@Test
	void diffListsCreatedChangedAndDeletedFiles() {
		WorkspaceChanges changes = WorkspaceChanges.diff(Map.of("keep", "1", "change", "1", "gone", "1"),
				Map.of("keep", "1", "change", "2", "new", "3"));

		assertThat(changes.upserts()).containsOnlyKeys("change", "new");
		assertThat(changes.deletes()).containsExactly("gone");
		assertThat(changes.touchedPaths()).containsExactly("change", "gone", "new");
		assertThat(WorkspaceChanges.diff(Map.of("a", "1"), Map.of("a", "1")).isEmpty()).isTrue();
	}

	@Test
	void commitAppliesCreatesChangesAndDeletes() {
		shared.write("change", "1");
		shared.write("gone", "1");
		Map<String, String> baseline = shared.files();

		shared.commit(baseline, WorkspaceChanges.diff(baseline, Map.of("change", "2", "new", "3")));

		assertThat(shared.files()).containsOnlyKeys("change", "new");
		assertThat(shared.read("change")).contains("2");
	}

	@Test
	void commitIsRejectedWhenAnotherNodeChangedATouchedFile() {
		shared.write("a.txt", "1");
		Map<String, String> baseline = shared.files();
		shared.write("a.txt", "someone else");

		assertThatThrownBy(() -> shared.commit(baseline, WorkspaceChanges.diff(baseline, Map.of("a.txt", "mine"))))
				.isInstanceOf(WorkspaceConflictException.class);
		assertThat(shared.read("a.txt")).contains("someone else");
	}

	@Test
	void commitIsRejectedWhenAnotherNodeCreatedTheSameNewFile() {
		Map<String, String> baseline = shared.files();
		shared.write("new.txt", "theirs");

		assertThatThrownBy(() -> shared.commit(baseline, WorkspaceChanges.diff(baseline, Map.of("new.txt", "mine"))))
				.isInstanceOf(WorkspaceConflictException.class);
	}

	@Test
	void commitIsAllOrNothing() {
		shared.write("a.txt", "1");
		Map<String, String> baseline = shared.files();
		shared.write("a.txt", "someone else");
		WorkspaceChanges changes = new WorkspaceChanges(Map.of("a.txt", "mine", "z-new.txt", "x"), Set.of());

		assertThatThrownBy(() -> shared.commit(baseline, changes)).isInstanceOf(WorkspaceConflictException.class);

		assertThat(shared.files()).containsOnlyKeys("a.txt");
	}

	@Test
	void commitThatWouldExceedTheFileLimitChangesNothing() {
		shared.write("a", "1");
		shared.write("b", "1");
		Map<String, String> baseline = shared.files();
		shared.write("c", "taken");

		assertThatThrownBy(() -> shared.commit(baseline, new WorkspaceChanges(Map.of("d", "x"), Set.of())))
				.isInstanceOf(WorkspaceConflictException.class);
		assertThat(shared.paths()).containsExactly("a", "b", "c");
	}

	@Test
	void commitOfAnOversizedFileIsRejected() {
		assertThatThrownBy(() -> shared.commit(Map.of(), new WorkspaceChanges(Map.of("big", "x".repeat(101)), Set.of())))
				.isInstanceOf(WorkspaceConflictException.class);
	}

	@Test
	void emptyCommitAlwaysSucceeds() {
		shared.write("a.txt", "1");

		shared.commit(Map.of(), new WorkspaceChanges(Map.of(), Set.of()));

		assertThat(shared.paths()).containsExactly("a.txt");
	}
}
