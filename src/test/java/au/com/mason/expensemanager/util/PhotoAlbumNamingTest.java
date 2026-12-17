package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class PhotoAlbumNamingTest {

	@Test
	void albumBaseName_stripsMonthYearAndNumber() {
		assertEquals("Camping Lerderderg", PhotoAlbumNaming.albumBaseName("Camping Lerderderg"));
		assertEquals("Camping Lerderderg", PhotoAlbumNaming.albumBaseName("Camping Lerderderg May 2026"));
		assertEquals("Camping Lerderderg", PhotoAlbumNaming.albumBaseName("Camping Lerderderg Oct 2026 (2)"));
		assertEquals("Camping Lerderderg", PhotoAlbumNaming.albumBaseName("Camping Lerderderg May 2026 Oct 2026"));
	}

	@Test
	void doubleMonthYearSuffix_detectedAndRepairedTowardFinalSuffix() {
		assertTrue(PhotoAlbumNaming.hasDoubleMonthYearSuffix("Camping Lerdergerg May 2026 Oct 2026"));
		assertFalse(PhotoAlbumNaming.hasDoubleMonthYearSuffix("Camping Lerdergerg Oct 2026"));
		assertEquals("Camping Lerdergerg May 2026",
			PhotoAlbumNaming.stripFinalMonthYearSuffix("Camping Lerdergerg May 2026 Oct 2026"));
		assertEquals("Oct 2026",
			PhotoAlbumNaming.finalMonthYearSuffix("Camping Lerdergerg May 2026 Oct 2026").orElseThrow());
		assertEquals("Camping Lerdergerg Oct 2026", PhotoAlbumNaming
			.withMonthYearSuffix(PhotoAlbumNaming.albumBaseName("Camping Lerdergerg May 2026 Oct 2026"), "Oct 2026"));
	}

	@Test
	void formatMonthYear_usesShortEnglishMonth() {
		assertEquals("May 2026", PhotoAlbumNaming.formatMonthYear(LocalDate.of(2026, 5, 12)));
		assertEquals("Oct 2026", PhotoAlbumNaming.formatMonthYear(LocalDate.of(2026, 10, 9)));
	}

	@Test
	void monthYearSuffix_readsDateFromMeta() {
		Map<String, Object> meta = new LinkedHashMap<>();
		meta.put(PhotoDateMetadata.DATE_FROM_KEY, "2026-10-09");
		meta.put(PhotoDateMetadata.DATE_TO_KEY, "2026-10-11");

		assertEquals("Oct 2026", PhotoAlbumNaming.monthYearSuffix(meta).orElseThrow());
	}

	@Test
	void sameAlbumFamily_matchesDatedVariants() {
		assertTrue(PhotoAlbumNaming.sameAlbumFamily("Camping Lerderderg May 2026", "Camping Lerderderg"));
		assertTrue(PhotoAlbumNaming.sameAlbumFamily("Camping Lerderderg", "Camping Lerderderg Oct 2026"));
		assertFalse(PhotoAlbumNaming.sameAlbumFamily("Camping Heathcote", "Camping Lerderderg"));
	}

	@Test
	void withMonthYearSuffix_buildsLabel() {
		assertEquals("Camping Lerderderg Oct 2026",
			PhotoAlbumNaming.withMonthYearSuffix("Camping Lerderderg", "Oct 2026"));
		assertEquals("Camping Lerderderg May 2026",
			PhotoAlbumNaming.withMonthYearSuffix("Camping Lerderderg May 2026", "May 2026"));
	}
}
