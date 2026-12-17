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
 * Disambiguates top-level photo album folder names with a month-year suffix
 * when the same trip name already exists (e.g. {@code Camping Lerderderg} →
 * {@code Camping Lerderderg May 2026} / {@code Camping Lerderderg Oct 2026}).
 */
public final class PhotoAlbumNaming {

	private static final DateTimeFormatter MONTH_YEAR = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);
	private static final Pattern DATED_SUFFIX = Pattern.compile(
		"^(.*)\\s+(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\\s+(\\d{4})(?:\\s+\\((\\d+)\\))?$",
		Pattern.CASE_INSENSITIVE);

	private PhotoAlbumNaming() {
	}

	/**
	 * Base album title without trailing {@code MMM yyyy} (and optional {@code (n)})
	 * suffixes. Strips repeatedly so corrupted double-dated names like
	 * {@code Trip May 2026 Oct 2026} collapse to {@code Trip}.
	 */
	public static String albumBaseName(String folderName) {
		String name = StringUtils.trimToEmpty(folderName);
		if (name.isEmpty()) {
			return name;
		}
		String previous;
		do {
			previous = name;
			Matcher matcher = DATED_SUFFIX.matcher(name);
			if (matcher.matches()) {
				name = matcher.group(1).trim();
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
		String base = albumBaseName(baseName);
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
	 * True when {@code folderName} is the same album family as {@code baseName}
	 * (exact base or base + month-year suffix).
	 */
	public static boolean sameAlbumFamily(String folderName, String baseName) {
		if (StringUtils.isBlank(folderName) || StringUtils.isBlank(baseName)) {
			return false;
		}
		return albumBaseName(folderName).equalsIgnoreCase(albumBaseName(baseName));
	}
}
