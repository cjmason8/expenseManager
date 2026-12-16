package au.com.mason.expensemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

class PhotoPathRemapTest {

	@Test
	void remap_stripsSharedFolderUploadPrefix() {
		List<String> remapped = PhotoService
			.remapPathsIntoFolder(List.of("Photos-1-001 (2)/a.jpg", "Photos-1-001 (2)/sub/b.jpg"), "Spike");

		assertEquals(List.of("Spike/a.jpg", "Spike/sub/b.jpg"), remapped);
	}

	@Test
	void remap_looseFilesGoDirectlyUnderTarget() {
		List<String> remapped = PhotoService.remapPathsIntoFolder(List.of("a.jpg", "b.png"), "Spike");

		assertEquals(List.of("Spike/a.jpg", "Spike/b.png"), remapped);
	}

	@Test
	void remap_leavesPathsAlreadyUnderTarget() {
		List<String> remapped = PhotoService.remapPathsIntoFolder(List.of("Spike/a.jpg", "Spike/b.jpg"), "Spike");

		assertEquals(List.of("Spike/a.jpg", "Spike/b.jpg"), remapped);
	}
}
