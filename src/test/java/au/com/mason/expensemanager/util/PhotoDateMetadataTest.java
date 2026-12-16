package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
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
	void overlaps_multiYearAlbumWithPartialSearchWindow() {
		Map<String, Object> meta = Map.of(PhotoDateMetadata.DATE_FROM_KEY, "2009-03-15", PhotoDateMetadata.DATE_TO_KEY,
			"2024-06-01");

		assertTrue(PhotoDateMetadata.overlaps(meta, LocalDate.of(2022, 1, 1), LocalDate.of(2026, 12, 31)));
		assertTrue(PhotoDateMetadata.overlaps(meta, LocalDate.of(2008, 1, 1), LocalDate.of(2009, 12, 31)));
		assertFalse(PhotoDateMetadata.overlaps(meta, LocalDate.of(2025, 1, 1), LocalDate.of(2026, 12, 31)));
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

	@Test
	void readDateRange_usesMinAndMaxAcrossMultipleValues() {
		Map<String, Object> meta = Map.of(PhotoDateMetadata.DATE_FROM_KEY, List.of("2024-01-01", "2009-06-01"),
			PhotoDateMetadata.DATE_TO_KEY, List.of("2010-01-01", "2024-12-31"));

		LocalDate[] range = PhotoDateMetadata.readDateRange(meta).orElseThrow();
		assertEquals(LocalDate.of(2009, 6, 1), range[0]);
		assertEquals(LocalDate.of(2024, 12, 31), range[1]);
		assertTrue(PhotoDateMetadata.overlaps(meta, LocalDate.of(2022, 1, 1), LocalDate.of(2026, 12, 31)));
	}

	@Test
	void parseFlexible_acceptsDatetimeAndYear() {
		assertEquals(LocalDate.of(2009, 1, 15), PhotoDateMetadata.parseFlexible("2009-01-15T08:30:00Z").orElseThrow());
		assertEquals(LocalDate.of(2024, 1, 1), PhotoDateMetadata.parseFlexible("2024").orElseThrow());
	}

	@Test
	void unionRanges_widensSpan() {
		LocalDate[] a = {LocalDate.of(2009, 1, 1), LocalDate.of(2011, 1, 1)};
		LocalDate[] b = {LocalDate.of(2020, 1, 1), LocalDate.of(2024, 6, 1)};
		LocalDate[] united = PhotoDateMetadata.unionRanges(a, b).orElseThrow();
		assertEquals(LocalDate.of(2009, 1, 1), united[0]);
		assertEquals(LocalDate.of(2024, 6, 1), united[1]);
	}
}
