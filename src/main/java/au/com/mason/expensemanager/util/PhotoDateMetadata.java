package au.com.mason.expensemanager.util;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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

	private PhotoDateMetadata() {
	}

	public static Optional<LocalDate> parseFlexible(String value) {
		if (StringUtils.isBlank(value)) {
			return Optional.empty();
		}
		String trimmed = value.trim();
		for (DateTimeFormatter formatter : List.of(ISO, DMY_DASH, DMY_SLASH)) {
			try {
				return Optional.of(LocalDate.parse(trimmed, formatter));
			} catch (DateTimeParseException ignored) {
				// try next
			}
		}
		return Optional.empty();
	}

	public static Optional<LocalDate> readDate(Map<String, Object> metaData, String key) {
		if (metaData == null || key == null) {
			return Optional.empty();
		}
		Object raw = metaData.get(key);
		if (raw == null) {
			return Optional.empty();
		}
		if (raw instanceof Collection<?> values) {
			for (Object value : values) {
				Optional<LocalDate> parsed = parseFlexible(String.valueOf(value));
				if (parsed.isPresent()) {
					return parsed;
				}
			}
			return Optional.empty();
		}
		return parseFlexible(String.valueOf(raw));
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
		Optional<LocalDate> itemFrom = readDate(metaData, DATE_FROM_KEY);
		Optional<LocalDate> itemTo = readDate(metaData, DATE_TO_KEY);
		if (itemFrom.isEmpty() && itemTo.isEmpty()) {
			return false;
		}
		LocalDate from = itemFrom.orElse(itemTo.get());
		LocalDate to = itemTo.orElse(itemFrom.get());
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
}
