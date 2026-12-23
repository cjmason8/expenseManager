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
	void albumBaseName_stripsPartSuffix() {
		assertEquals("Asia 2025", PhotoAlbumNaming.albumBaseName("Asia 2025"));
		assertEquals("Asia 2025", PhotoAlbumNaming.albumBaseName("Asia 2025 - Part 1"));
		assertEquals("Asia 2025", PhotoAlbumNaming.albumBaseName("Asia 2025 - Part 2"));
		assertEquals("Tonga Fiji New Zealand 2015",
			PhotoAlbumNaming.albumBaseName("Tonga Fiji New Zealand 2015 - Part1"));
		assertEquals("Europe 2025", PhotoAlbumNaming.albumBaseName("Europe 2025 – Part 3"));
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
	void sameAlbumFamily_matchesTripYearParts() {
		assertTrue(PhotoAlbumNaming.sameAlbumFamily("Asia 2025 - Part 1", "Asia 2025"));
		assertTrue(PhotoAlbumNaming.sameAlbumFamily("Asia 2025 - Part 2", "Asia 2025 - Part 1"));
		assertTrue(
			PhotoAlbumNaming.sameAlbumFamily("Tonga Fiji New Zealand 2015 - Part1", "Tonga Fiji New Zealand 2015"));
		assertFalse(PhotoAlbumNaming.sameAlbumFamily("Asia 2025", "Europe 2025"));
		assertFalse(PhotoAlbumNaming.sameAlbumFamily("Asia 2024", "Asia 2025"));
	}

	@Test
	void withMonthYearSuffix_buildsLabel() {
		assertEquals("Camping Lerderderg Oct 2026",
			PhotoAlbumNaming.withMonthYearSuffix("Camping Lerderderg", "Oct 2026"));
		assertEquals("Camping Lerderderg May 2026",
			PhotoAlbumNaming.withMonthYearSuffix("Camping Lerderderg May 2026", "May 2026"));
	}

	@Test
	void withPartSuffix_buildsLabel() {
		assertEquals("Asia 2025 - Part 1", PhotoAlbumNaming.withPartSuffix("Asia 2025", 1));
		assertEquals("Asia 2025 - Part 2", PhotoAlbumNaming.withPartSuffix("Asia 2025 - Part 1", 2));
		assertEquals("Europe 2025 - Part 3", PhotoAlbumNaming.withPartSuffix("Europe 2025", 3));
	}

	@Test
	void isTripYearAlbum_detectsTripPlusYear() {
		assertTrue(PhotoAlbumNaming.isTripYearAlbum("Asia 2025"));
		assertTrue(PhotoAlbumNaming.isTripYearAlbum("Europe 2025"));
		assertTrue(PhotoAlbumNaming.isTripYearAlbum("Asia 2025 - Part 1"));
		assertTrue(PhotoAlbumNaming.isTripYearAlbum("Tonga Fiji New Zealand 2015 - Part1"));
		assertFalse(PhotoAlbumNaming.isTripYearAlbum("Camping Lerderderg"));
		assertFalse(PhotoAlbumNaming.isTripYearAlbum("Camping Lerderderg May 2026"));
		assertFalse(PhotoAlbumNaming.isTripYearAlbum("Camping Heathcote"));
		assertFalse(PhotoAlbumNaming.isTripYearAlbum("Sunrises and Sunsets"));
		assertFalse(PhotoAlbumNaming.isTripYearAlbum("Thailand Phillipines Chris 50th trip"));
	}

	@Test
	void isCampingAlbum_detectsCampingWordOnly() {
		assertTrue(PhotoAlbumNaming.isCampingAlbum("Camping Lerderderg"));
		assertTrue(PhotoAlbumNaming.isCampingAlbum("Camping Lerderderg May 2026"));
		assertTrue(PhotoAlbumNaming.isCampingAlbum("camping Heathcote"));
		assertFalse(PhotoAlbumNaming.isCampingAlbum("Sarah Camp"));
		assertFalse(PhotoAlbumNaming.isCampingAlbum("Thailand Phillipines Chris 50th trip"));
		assertFalse(PhotoAlbumNaming.isCampingAlbum("Asia 2025"));
		assertFalse(PhotoAlbumNaming.isCampingAlbum("Sunrises and Sunsets"));
	}

	@Test
	void isTripAlbum_usesPartNumbersUnlessCamping() {
		assertTrue(PhotoAlbumNaming.isTripAlbum("Asia 2025"));
		assertTrue(PhotoAlbumNaming.isTripAlbum("Japan/Singapore/Hong Kong 2025"));
		assertTrue(PhotoAlbumNaming.isTripAlbum("Thailand/Phillipines Chris 50th trip"));
		assertTrue(PhotoAlbumNaming.isTripAlbum("Thailand"));
		assertTrue(PhotoAlbumNaming.isTripAlbum("Europe"));
		assertTrue(PhotoAlbumNaming.isTripAlbum("Tonga Fiji New Zealand 2015"));
		assertTrue(PhotoAlbumNaming.isTripAlbum("Sunrises and Sunsets"));
		assertTrue(PhotoAlbumNaming.isTripAlbum("Christmas"));
		assertTrue(PhotoAlbumNaming.isTripAlbum("Christmas 2024"));
		assertFalse(PhotoAlbumNaming.isTripAlbum("Camping Lerderderg"));
		assertFalse(PhotoAlbumNaming.isTripAlbum("Camping Lerderderg May 2026"));
	}

	@Test
	void partNumber_readsSuffix() {
		assertEquals(1, PhotoAlbumNaming.partNumber("Asia 2025 - Part 1").orElseThrow());
		assertEquals(2, PhotoAlbumNaming.partNumber("Asia 2025 - Part 2").orElseThrow());
		assertEquals(1, PhotoAlbumNaming.partNumber("Tonga Fiji New Zealand 2015 - Part1").orElseThrow());
		assertTrue(PhotoAlbumNaming.partNumber("Asia 2025").isEmpty());
	}

	@Test
	void tripYearFamily_detectsPartsWhenPlainNameGone() {
		String plain = "Japan/Singapore/Hong Kong 2025";
		String pathSafe = "Japan Singapore Hong Kong 2025";
		String part1 = PhotoAlbumNaming.withPartSuffix(plain, 1);
		String part2 = PhotoAlbumNaming.withPartSuffix(plain, 2);

		assertEquals("Japan Singapore Hong Kong 2025 - Part 1", part1);
		assertEquals("Japan Singapore Hong Kong 2025 - Part 2", part2);
		assertEquals(pathSafe, PhotoAlbumNaming.pathSafeAlbumName(plain));
		assertEquals(pathSafe, PhotoAlbumNaming.normalizeAlbumKey(plain));
		assertTrue(PhotoAlbumNaming.isTripYearAlbum(plain));
		assertTrue(PhotoAlbumNaming.sameAlbumFamily(plain, pathSafe));
		assertTrue(PhotoAlbumNaming.sameAlbumFamily(plain, part1));
		assertTrue(PhotoAlbumNaming.sameAlbumFamily(plain, part2));
		assertTrue(PhotoAlbumNaming.sameAlbumFamily(part1, part2));

		// Third upload still matches the family via Part 1 / Part 2 only.
		int nextPart = 1;
		for (String existing : new String[]{part1, part2}) {
			nextPart = Math.max(nextPart, PhotoAlbumNaming.partNumber(existing).orElse(0) + 1);
		}
		assertEquals(3, nextPart);
		assertEquals("Japan Singapore Hong Kong 2025 - Part 3", PhotoAlbumNaming.withPartSuffix(plain, nextPart));
	}
}
