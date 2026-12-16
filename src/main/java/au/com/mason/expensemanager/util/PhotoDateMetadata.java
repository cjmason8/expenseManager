package au.com.mason.expensemanager.util;

import java.time.LocalDate;
import java.time.Year;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;

public final class PhotoDateMetadata {

	public static final String DATE_FROM_KEY = "dateFrom";
	public static final String DATE_TO_KEY = "dateTo";

	private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE;
	private static final DateTimeFormatter DMY_DASH = DateTimeFormatter.ofPattern("dd-MM-yyyy");
	private static final DateTimeFormatter DMY_SLASH = DateTimeFormatter.ofPattern("dd/MM/yyyy");
	private static final DateTimeFormatter YEAR_MONTH = DateTimeFormatter.ofPattern("yyyy-MM");

	private PhotoDateMetadata() {
	}

	public static Optional<LocalDate> parseFlexible(String value) {
		if (StringUtils.isBlank(value)) {
			return Optional.empty();
		}
		String trimmed = value.trim();
		// Allow datetime / offset suffixes: 2009-01-15T12:00:00Z → date part
		if (trimmed.length() > 10 && (trimmed.charAt(10) == 'T' || trimmed.charAt(10) == ' ')) {
			trimmed = trimmed.substring(0, 10);
		}
		for (DateTimeFormatter formatter : List.of(ISO, DMY_DASH, DMY_SLASH)) {
			try {
				return Optional.of(LocalDate.parse(trimmed, formatter));
			} catch (DateTimeParseException ignored) {
				// try next
			}
		}
		if (trimmed.length() == 7) {
			try {
				YearMonth ym = YearMonth.parse(trimmed, YEAR_MONTH);
				return Optional.of(ym.atDay(1));
			} catch (DateTimeParseException ignored) {
				// fall through
			}
		}
		if (trimmed.length() == 4 && trimmed.chars().allMatch(Character::isDigit)) {
			try {
				return Optional.of(Year.parse(trimmed).atDay(1));
			} catch (DateTimeParseException ignored) {
				// fall through
			}
		}
		return Optional.empty();
	}

	public static Optional<LocalDate> readDate(Map<String, Object> metaData, String key) {
		return readDates(metaData, key).stream().findFirst();
	}

	/**
	 * All parseable dates stored under {@code key} (string or collection).
	 */
	public static List<LocalDate> readDates(Map<String, Object> metaData, String key) {
		List<LocalDate> dates = new ArrayList<>();
		if (metaData == null || key == null) {
			return dates;
		}
		Object raw = metaData.get(key);
		if (raw == null) {
			return dates;
		}
		if (raw instanceof Collection<?> values) {
			for (Object value : values) {
				parseFlexible(String.valueOf(value)).ifPresent(dates::add);
			}
		} else {
			parseFlexible(String.valueOf(raw)).ifPresent(dates::add);
		}
		return dates;
	}

	/**
	 * Effective [from, to] for an item: earliest dateFrom (or dateTo) through
	 * latest dateTo (or dateFrom). Multiple values under either key are included so
	 * a folder that accumulated several stamps still spans the full timeline.
	 */
	public static Optional<LocalDate[]> readDateRange(Map<String, Object> metaData) {
		List<LocalDate> fromDates = readDates(metaData, DATE_FROM_KEY);
		List<LocalDate> toDates = readDates(metaData, DATE_TO_KEY);
		if (fromDates.isEmpty() && toDates.isEmpty()) {
			return Optional.empty();
		}
		LocalDate from = minDate(fromDates).or(() -> minDate(toDates)).orElse(null);
		LocalDate to = maxDate(toDates).or(() -> maxDate(fromDates)).orElse(null);
		if (from == null || to == null) {
			return Optional.empty();
		}
		if (to.isBefore(from)) {
			LocalDate swap = from;
			from = to;
			to = swap;
		}
		return Optional.of(new LocalDate[]{from, to});
	}

	/**
	 * True when the item's [dateFrom, dateTo] overlaps the search [from, to].
	 * Missing item dates never match a date search. Open-ended search bounds are
	 * allowed (null from/to).
	 */
	public static boolean overlaps(Map<String, Object> metaData, LocalDate searchFrom, LocalDate searchTo) {
		if (searchFrom == null && searchTo == null) {
			return true;
		}
		Optional<LocalDate[]> range = readDateRange(metaData);
		if (range.isEmpty()) {
			return false;
		}
		return rangeOverlaps(range.get()[0], range.get()[1], searchFrom, searchTo);
	}

	public static boolean rangeOverlaps(LocalDate itemFrom, LocalDate itemTo, LocalDate searchFrom,
		LocalDate searchTo) {
		if (itemFrom == null && itemTo == null) {
			return false;
		}
		LocalDate from = itemFrom != null ? itemFrom : itemTo;
		LocalDate to = itemTo != null ? itemTo : itemFrom;
		if (to.isBefore(from)) {
			LocalDate swap = from;
			from = to;
			to = swap;
		}
		if (searchFrom != null && to.isBefore(searchFrom)) {
			return false;
		}
		if (searchTo != null && from.isAfter(searchTo)) {
			return false;
		}
		return true;
	}

	/**
	 * Earliest–latest across two optional ranges (either side may be null).
	 */
	public static Optional<LocalDate[]> unionRanges(LocalDate[] a, LocalDate[] b) {
		LocalDate from = null;
		LocalDate to = null;
		if (a != null && a.length >= 2 && a[0] != null && a[1] != null) {
			from = a[0];
			to = a[1];
		}
		if (b != null && b.length >= 2 && b[0] != null && b[1] != null) {
			from = from == null || b[0].isBefore(from) ? b[0] : from;
			to = to == null || b[1].isAfter(to) ? b[1] : to;
		}
		if (from == null || to == null) {
			return Optional.empty();
		}
		if (to.isBefore(from)) {
			return Optional.of(new LocalDate[]{to, from});
		}
		return Optional.of(new LocalDate[]{from, to});
	}

	private static Optional<LocalDate> minDate(List<LocalDate> dates) {
		return dates.stream().min(LocalDate::compareTo);
	}

	private static Optional<LocalDate> maxDate(List<LocalDate> dates) {
		return dates.stream().max(LocalDate::compareTo);
	}
}
