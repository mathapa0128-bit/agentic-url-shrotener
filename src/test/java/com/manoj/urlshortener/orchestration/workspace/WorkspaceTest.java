package com.manoj.urlshortener.orchestration.workspace;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceTest {

	private final Workspace workspace = new Workspace(10, 100);

	@Test
	void writtenFileCanBeReadBackAndListedInPathOrder() {
		workspace.write("src/B.java", "b");
		workspace.write("src/A.java", "a");

		assertThat(workspace.read("src/A.java")).contains("a");
		assertThat(workspace.paths()).containsExactly("src/A.java", "src/B.java");
		assertThat(workspace.read("missing.txt")).isEmpty();
	}

	@Test
	void deleteReportsWhetherAFileWasRemoved() {
		workspace.write("a.txt", "a");

		assertThat(workspace.delete("a.txt")).isTrue();
		assertThat(workspace.delete("a.txt")).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "/etc/passwd", "../x", "a/../b", "a/./b", "a//b", "a\\b", "a b.txt", "a/", "C:/x" })
	void unsafePathsAreRejected(String path) {
		assertThatThrownBy(() -> workspace.write(path, "x")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> workspace.read(path)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void nullPathAndNullContentAreRejected() {
		assertThatThrownBy(() -> workspace.write(null, "x")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> workspace.write("a.txt", null)).isInstanceOf(NullPointerException.class);
	}

	@Test
	void fileOverTheSizeLimitIsRejectedAndNothingIsStored() {
		assertThatThrownBy(() -> workspace.write("big.txt", "x".repeat(101))).isInstanceOf(IllegalStateException.class);

		assertThat(workspace.paths()).isEmpty();
	}

	@Test
	void fileCountLimitBlocksNewFilesButStillAllowsOverwrites() {
		Workspace small = new Workspace(2, 100);
		small.write("a.txt", "1");
		small.write("b.txt", "2");

		assertThatThrownBy(() -> small.write("c.txt", "3")).isInstanceOf(IllegalStateException.class);
		small.write("a.txt", "changed");
		assertThat(small.read("a.txt")).contains("changed");
	}

	@Test
	void invalidLimitsAreRejected() {
		assertThatThrownBy(() -> new Workspace(0, 10)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Workspace(10, 0)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void contentHashDependsOnPathsAndContentNotInsertionOrder() {
		Workspace first = new Workspace(10, 100);
		first.write("a.txt", "1");
		first.write("b.txt", "2");
		Workspace second = new Workspace(10, 100);
		second.write("b.txt", "2");
		second.write("a.txt", "1");
		Workspace different = new Workspace(10, 100);
		different.write("a.txt", "1");
		different.write("b.txt", "3");

		assertThat(first.contentHash()).isEqualTo(second.contentHash());
		assertThat(first.contentHash()).isNotEqualTo(different.contentHash());
	}

	@Test
	void movingContentBetweenFilesChangesTheHash() {
		Workspace one = new Workspace(10, 100);
		one.write("a", "bc");
		one.write("d", "");
		Workspace two = new Workspace(10, 100);
		two.write("a", "b");
		two.write("d", "c");

		assertThat(one.contentHash()).isNotEqualTo(two.contentHash());
	}

	@Test
	void rollbackRestoresChangedDeletedAndRemovesCreatedFiles() {
		workspace.write("keep.txt", "v1");
		workspace.write("gone.txt", "will be deleted");
		WorkspaceSnapshot snapshot = workspace.snapshot("before agent");

		workspace.write("keep.txt", "v2");
		workspace.delete("gone.txt");
		workspace.write("new.txt", "created later");
		String restoredHash = workspace.rollbackTo(snapshot.id());

		assertThat(workspace.files()).containsOnlyKeys("keep.txt", "gone.txt");
		assertThat(workspace.read("keep.txt")).contains("v1");
		assertThat(workspace.read("gone.txt")).contains("will be deleted");
		assertThat(restoredHash).isEqualTo(snapshot.contentHash()).isEqualTo(workspace.contentHash());
	}

	@Test
	void snapshotIsNotAffectedByLaterChanges() {
		workspace.write("a.txt", "1");
		WorkspaceSnapshot snapshot = workspace.snapshot("s");

		workspace.write("a.txt", "2");

		assertThat(snapshot.files()).containsEntry("a.txt", "1");
		assertThatThrownBy(() -> snapshot.files().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
	}

	@Test
	void snapshotsGetSequentialIdsAndSurviveARollback() {
		WorkspaceSnapshot first = workspace.snapshot("first");
		workspace.write("a.txt", "1");
		WorkspaceSnapshot second = workspace.snapshot("second");

		workspace.rollbackTo(first.id());

		assertThat(first.id()).isEqualTo("snap-1");
		assertThat(second.id()).isEqualTo("snap-2");
		assertThat(workspace.snapshots()).extracting(WorkspaceSnapshot::id).containsExactly("snap-1", "snap-2");
		assertThat(workspace.findSnapshot("snap-2")).contains(second);
		workspace.rollbackTo(second.id());
		assertThat(workspace.read("a.txt")).contains("1");
	}

	@Test
	void unknownSnapshotIsRejectedAndLeavesFilesUntouched() {
		workspace.write("a.txt", "1");

		assertThatThrownBy(() -> workspace.rollbackTo("snap-99")).isInstanceOf(IllegalArgumentException.class);
		assertThat(workspace.read("a.txt")).contains("1");
	}

	@Test
	void blankSnapshotLabelIsRejectedWithoutConsumingAnId() {
		assertThatThrownBy(() -> workspace.snapshot(" ")).isInstanceOf(IllegalArgumentException.class);

		assertThat(workspace.snapshot("ok").id()).isEqualTo("snap-1");
	}

	@RepeatedTest(30)
	@Timeout(10)
	void concurrentWritesToDifferentFilesAreAllKept() throws Exception {
		Workspace shared = new Workspace(100, 100);
		int threads = 8;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<?>> futures = new ArrayList<>();
			for (int t = 0; t < threads; t++) {
				int id = t;
				futures.add(pool.submit(() -> {
					start.await();
					for (int i = 0; i < 10; i++) {
						shared.write("t" + id + "/f" + i + ".txt", "x");
					}
					return null;
				}));
			}
			start.countDown();
			for (Future<?> future : futures) {
				future.get(5, TimeUnit.SECONDS);
			}
		}
		finally {
			pool.shutdownNow();
		}

		assertThat(shared.paths()).hasSize(80);
	}
}
