package au.com.mason.expensemanager.util;

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.Optional;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.mp4.Mp4Directory;

public final class ImageCaptureDates {

	private static final DateTimeFormatter EXIF_DATE = DateTimeFormatter.ofPattern("yyyy:MM:dd");
	private static final DateTimeFormatter COMPACT_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
	/** Camera-style names such as 20191005_162129.jpg or IMG_20191005.jpg. */
	private static final Pattern FILE_NAME_DATE = Pattern
		.compile("(?<!\\d)((?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01]))(?!\\d)");

	private ImageCaptureDates() {
	}

	/**
	 * Best-effort capture calendar date from image EXIF (DateTimeOriginal,
	 * DateTimeDigitized, then DateTime). Returns empty when metadata is missing or
	 * unreadable.
	 */
	public static Optional<LocalDate> readCaptureDate(byte[] imageBytes) {
		if (imageBytes == null || imageBytes.length == 0) {
			return Optional.empty();
		}
		try {
			Metadata metadata = ImageMetadataReader.readMetadata(new ByteArrayInputStream(imageBytes));
			ExifSubIFDDirectory sub = metadata.getFirstDirectoryOfType(ExifSubIFDDirectory.class);
			if (sub != null) {
				Optional<LocalDate> original = parseExifDate(sub.getString(ExifSubIFDDirectory.TAG_DATETIME_ORIGINAL));
				if (original.isPresent()) {
					return original;
				}
				Optional<LocalDate> digitized = parseExifDate(
					sub.getString(ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED));
				if (digitized.isPresent()) {
					return digitized;
				}
			}
			ExifIFD0Directory ifd0 = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
			if (ifd0 != null) {
				Optional<LocalDate> dateTime = parseExifDate(ifd0.getString(ExifIFD0Directory.TAG_DATETIME));
				if (dateTime.isPresent()) {
					return dateTime;
				}
			}
			Mp4Directory mp4 = metadata.getFirstDirectoryOfType(Mp4Directory.class);
			if (mp4 != null && mp4.containsTag(Mp4Directory.TAG_CREATION_TIME)) {
				Date created = mp4.getDate(Mp4Directory.TAG_CREATION_TIME);
				if (created != null) {
					return Optional.of(created.toInstant().atZone(TimeZone.getDefault().toZoneId()).toLocalDate());
				}
			}
		} catch (Exception ignored) {
			return Optional.empty();
		}
		return Optional.empty();
	}

	/**
	 * Capture date from EXIF/MP4 metadata, then from a camera-style file name.
	 */
	public static Optional<LocalDate> readCaptureDate(byte[] imageBytes, String fileName) {
		Optional<LocalDate> fromBytes = readCaptureDate(imageBytes);
		if (fromBytes.isPresent()) {
			return fromBytes;
		}
		return readDateFromFileName(fileName);
	}

	public static Optional<LocalDate> readDateFromFileName(String fileName) {
		if (StringUtils.isBlank(fileName)) {
			return Optional.empty();
		}
		String base = fileName;
		int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
		if (slash >= 0 && slash < base.length() - 1) {
			base = base.substring(slash + 1);
		}
		Matcher matcher = FILE_NAME_DATE.matcher(base);
		if (!matcher.find()) {
			return Optional.empty();
		}
		try {
			return Optional.of(LocalDate.parse(matcher.group(1), COMPACT_DATE));
		} catch (DateTimeParseException ignored) {
			return Optional.empty();
		}
	}

	static Optional<LocalDate> parseExifDate(String value) {
		if (StringUtils.isBlank(value) || value.length() < 10) {
			return Optional.empty();
		}
		try {
			LocalDate date = LocalDate.parse(value.substring(0, 10), EXIF_DATE);
			if (date.getYear() < 1900) {
				return Optional.empty();
			}
			return Optional.of(date);
		} catch (DateTimeParseException ignored) {
			return Optional.empty();
		}
	}
}
