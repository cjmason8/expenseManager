package au.com.mason.expensemanager.util;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

/**
 * Disambiguates top-level photo album folder names.
 * <ul>
 * <li>Camping albums (the word {@code Camping} is in the name): month-year
 * suffix (e.g. {@code Camping Lerderderg} → {@code Camping Lerderderg May 2026}
 * / {@code Camping Lerderderg Oct 2026}).</li>
 * <li>Other albums, including trip place names: part numbers (e.g.
 * {@code Asia 2025}, {@code Thailand Phillipines} → {@code - Part 1} /
 * {@code - Part 2}).</li>
 * </ul>
 */
public final class PhotoAlbumNaming {

	private static final DateTimeFormatter MONTH_YEAR = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);
	private static final Pattern DATED_SUFFIX = Pattern.compile(
		"^(.*)\\s+(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\\s+(\\d{4})(?:\\s+\\((\\d+)\\))?$",
		Pattern.CASE_INSENSITIVE);
	/** {@code Asia 2025 - Part 1}, {@code ... Part1}, en/em dashes. */
	private static final Pattern PART_SUFFIX = Pattern.compile("^(.*?)\\s*[-–—]?\\s*Part\\s*(\\d+)$",
		Pattern.CASE_INSENSITIVE);
	/** Trip title ending in a calendar year, e.g. {@code Asia 2025}. */
	private static final Pattern TRIP_YEAR = Pattern.compile("^(.+?)\\s+(\\d{4})$");
	/** Camping albums use month-year suffixes, e.g. {@code Camping Lerderderg}. */
	private static final Pattern CAMPING_WORD = Pattern.compile("\\bcamping\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern MONTH_TOKEN = Pattern.compile("^(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)$",
		Pattern.CASE_INSENSITIVE);

	private PhotoAlbumNaming() {
	}

	/**
	 * Base album title without trailing part numbers or {@code MMM yyyy} (and
	 * optional {@code (n)}) suffixes. Strips repeatedly so corrupted double-dated
	 * names like {@code Trip May 2026 Oct 2026} collapse to {@code Trip}.
	 */
	public static String albumBaseName(String folderName) {
		String name = StringUtils.trimToEmpty(folderName);
		if (name.isEmpty()) {
			return name;
		}
		String previous;
		do {
			previous = name;
			Matcher part = PART_SUFFIX.matcher(name);
			if (part.matches()) {
				name = part.group(1).trim();
				continue;
			}
			Matcher dated = DATED_SUFFIX.matcher(name);
			if (dated.matches()) {
				name = dated.group(1).trim();
			}
		} while (!name.equals(previous));
		return name;
	}

	/**
	 * Strips only the final {@code MMM yyyy} suffix once (leaves earlier ones).
	 * Useful when repairing {@code Trip May 2026 Oct 2026} → intended
	 * {@code Trip Oct 2026}.
	 */
	public static String stripFinalMonthYearSuffix(String folderName) {
		String name = StringUtils.trimToEmpty(folderName);
		if (name.isEmpty()) {
			return name;
		}
		Matcher matcher = DATED_SUFFIX.matcher(name);
		if (matcher.matches()) {
			return matcher.group(1).trim();
		}
		return name;
	}

	public static Optional<String> finalMonthYearSuffix(String folderName) {
		String name = StringUtils.trimToEmpty(folderName);
		if (name.isEmpty()) {
			return Optional.empty();
		}
		Matcher matcher = DATED_SUFFIX.matcher(name);
		if (!matcher.matches()) {
			return Optional.empty();
		}
		String month = matcher.group(2);
		String year = matcher.group(3);
		String normalized = month.substring(0, 1).toUpperCase(Locale.ENGLISH)
			+ month.substring(1).toLowerCase(Locale.ENGLISH) + " " + year;
		return Optional.of(normalized);
	}

	/**
	 * True when more than one trailing month-year suffix is present (e.g.
	 * {@code Trip May 2026 Oct 2026}), usually from a path-prefix rename bug.
	 */
	public static boolean hasDoubleMonthYearSuffix(String folderName) {
		String name = StringUtils.trimToEmpty(folderName);
		if (!hasMonthYearSuffix(name)) {
			return false;
		}
		return hasMonthYearSuffix(stripFinalMonthYearSuffix(name));
	}

	public static boolean hasMonthYearSuffix(String folderName) {
		return StringUtils.isNotBlank(folderName) && DATED_SUFFIX.matcher(folderName.trim()).matches();
	}

	public static boolean hasPartSuffix(String folderName) {
		return StringUtils.isNotBlank(folderName) && PART_SUFFIX.matcher(folderName.trim()).matches();
	}

	/**
	 * Part number from a {@code - Part N} suffix, or empty when absent.
	 */
	public static Optional<Integer> partNumber(String folderName) {
		String name = StringUtils.trimToEmpty(folderName);
		if (name.isEmpty()) {
			return Optional.empty();
		}
		Matcher matcher = PART_SUFFIX.matcher(name);
		if (!matcher.matches()) {
			return Optional.empty();
		}
		try {
			int part = Integer.parseInt(matcher.group(2));
			return part > 0 ? Optional.of(part) : Optional.empty();
		} catch (NumberFormatException ignored) {
			return Optional.empty();
		}
	}

	/**
	 * Collapses {@code /} and {@code \} to spaces so Google-style titles like
	 * {@code Japan/Singapore/Hong Kong 2025} match the path-safe form
	 * {@code Japan Singapore Hong Kong 2025}. Does not strip Part / month-year
	 * suffixes.
	 */
	public static String pathSafeAlbumName(String folderName) {
		return StringUtils.trimToEmpty(folderName).replace('\\', ' ').replace('/', ' ').replaceAll("\\s+", " ").trim();
	}

	/**
	 * Family key: path-safe {@link #albumBaseName} (Part / month-year stripped,
	 * slashes normalized). Use for matching related albums.
	 */
	public static String normalizeAlbumKey(String folderName) {
		return pathSafeAlbumName(albumBaseName(folderName));
	}

	/**
	 * True when the album family is a trip title that already includes a year (e.g.
	 * {@code Asia 2025}, {@code Tonga Fiji New Zealand 2015 - Part 1}). Year is not
	 * required for Part numbering; non-camping albums use Parts either way.
	 */
	public static boolean isTripYearAlbum(String folderName) {
		String base = normalizeAlbumKey(folderName);
		if (StringUtils.isBlank(base) || hasMonthYearSuffix(base)) {
			return false;
		}
		Matcher matcher = TRIP_YEAR.matcher(base);
		if (!matcher.matches()) {
			return false;
		}
		String beforeYear = matcher.group(1).trim();
		int lastSpace = beforeYear.lastIndexOf(' ');
		String lastToken = lastSpace < 0 ? beforeYear : beforeYear.substring(lastSpace + 1);
		return !MONTH_TOKEN.matcher(lastToken).matches();
	}

	/**
	 * True when the album name contains the word {@code Camping}, so a second
	 * upload of the same name uses month-year suffixes.
	 */
	public static boolean isCampingAlbum(String folderName) {
		String base = normalizeAlbumKey(folderName);
		return StringUtils.isNotBlank(base) && CAMPING_WORD.matcher(base).find();
	}

	/**
	 * Non-camping albums use Part numbers on collision, including place-name trips
	 * such as {@code Asia 2025}, {@code Thailand}, {@code Tonga Fiji}.
	 */
	public static boolean isTripAlbum(String folderName) {
		return StringUtils.isNotBlank(normalizeAlbumKey(folderName)) && !isCampingAlbum(folderName);
	}

	/**
	 * {@code May 2026}-style label from folder/upload metadata (uses the range
	 * start month).
	 */
	public static Optional<String> monthYearSuffix(Map<String, Object> metaData) {
		return PhotoDateMetadata.readDateRange(metaData).map(range -> formatMonthYear(range[0]));
	}

	public static String formatMonthYear(LocalDate date) {
		if (date == null) {
			return "Undated";
		}
		// ENGLISH locale yields "May", "Oct", etc.
		String formatted = date.format(MONTH_YEAR);
		return formatted.substring(0, 1).toUpperCase(Locale.ENGLISH) + formatted.substring(1);
	}

	public static String withMonthYearSuffix(String baseName, String monthYear) {
		String base = normalizeAlbumKey(baseName);
		String suffix = StringUtils.trimToNull(monthYear);
		if (suffix == null) {
			suffix = "Undated";
		}
		if (StringUtils.isBlank(base)) {
			return suffix;
		}
		return base + " " + suffix;
	}

	/**
	 * {@code Asia 2025 - Part 1}-style label. {@code partNumber} must be
	 * {@code >= 1}.
	 */
	public static String withPartSuffix(String baseName, int partNumber) {
		String base = normalizeAlbumKey(baseName);
		int part = Math.max(1, partNumber);
		if (StringUtils.isBlank(base)) {
			return "Part " + part;
		}
		return base + " - Part " + part;
	}

	/**
	 * True when {@code folderName} is the same album family as {@code baseName}
	 * (exact base, base + month-year, or base + Part N). Slash and space variants
	 * of the same title are treated as one family.
	 */
	public static boolean sameAlbumFamily(String folderName, String baseName) {
		if (StringUtils.isBlank(folderName) || StringUtils.isBlank(baseName)) {
			return false;
		}
		return normalizeAlbumKey(folderName).equalsIgnoreCase(normalizeAlbumKey(baseName));
	}
}
