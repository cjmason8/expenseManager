package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.Map;

import org.junit.jupiter.api.Test;

class PhotoDateMetadataTest {

	@Test
	void overlaps_folderRangeWithSearchWindow() {
		Map<String, Object> meta = Map.of(PhotoDateMetadata.DATE_FROM_KEY, "2003-04-01", PhotoDateMetadata.DATE_TO_KEY,
			"2003-05-31");

		assertTrue(PhotoDateMetadata.overlaps(meta, LocalDate.of(2003, 1, 1), LocalDate.of(2003, 12, 31)));
		assertTrue(PhotoDateMetadata.overlaps(meta, LocalDate.of(2003, 5, 1), LocalDate.of(2003, 5, 15)));
		assertFalse(PhotoDateMetadata.overlaps(meta, LocalDate.of(2004, 1, 1), LocalDate.of(2004, 12, 31)));
	}

	@Test
	void overlaps_singleDayPhoto() {
		Map<String, Object> meta = Map.of(PhotoDateMetadata.DATE_FROM_KEY, "2025-11-10", PhotoDateMetadata.DATE_TO_KEY,
			"2025-11-10");

		assertTrue(PhotoDateMetadata.overlaps(meta, LocalDate.of(2025, 11, 1), LocalDate.of(2025, 11, 30)));
		assertFalse(PhotoDateMetadata.overlaps(meta, LocalDate.of(2025, 10, 1), LocalDate.of(2025, 10, 31)));
	}

	@Test
	void overlaps_missingDatesDoNotMatchDateSearch() {
		assertFalse(PhotoDateMetadata.overlaps(Map.of(), LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31)));
	}
}
