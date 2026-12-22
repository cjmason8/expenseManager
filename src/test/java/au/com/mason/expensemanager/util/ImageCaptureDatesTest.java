package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Optional;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

class ImageCaptureDatesTest {

	@Test
	void parseExifDate_readsCalendarDay() {
		assertEquals(Optional.of(LocalDate.of(2012, 11, 13)), ImageCaptureDates.parseExifDate("2012:11:13 14:22:01"));
		assertEquals(Optional.empty(), ImageCaptureDates.parseExifDate("not-a-date"));
		assertEquals(Optional.empty(), ImageCaptureDates.parseExifDate("0000:00:00 00:00:00"));
		assertEquals(Optional.empty(), ImageCaptureDates.parseExifDate("0000:01:01 00:00:00"));
	}

	@Test
	void readCaptureDate_emptyBytes() {
		assertEquals(Optional.empty(), ImageCaptureDates.readCaptureDate(new byte[0]));
		assertEquals(Optional.empty(), ImageCaptureDates.readCaptureDate(null));
	}

	@Test
	void readDateFromFileName_readsCameraStyleDay() {
		assertEquals(Optional.of(LocalDate.of(2019, 10, 5)),
			ImageCaptureDates.readDateFromFileName("20191005_162129.jpg"));
		assertEquals(Optional.of(LocalDate.of(2015, 2, 8)),
			ImageCaptureDates.readDateFromFileName("Spike/20150208_085821.jpg"));
		assertEquals(Optional.empty(), ImageCaptureDates.readDateFromFileName("1000002.jpg"));
		assertEquals(Optional.empty(), ImageCaptureDates.readDateFromFileName("DSC06929.JPG"));
	}

	@Test
	void readCaptureDate_fallsBackToFileNameWhenExifMissing() {
		assertEquals(Optional.of(LocalDate.of(2019, 10, 5)),
			ImageCaptureDates.readCaptureDate(new byte[]{1, 2, 3}, "20191005_162129.jpg"));
	}

	@Test
	void readCaptureDate_fromJpegWithExif() throws Exception {
		byte[] jpeg = jpegWithExifDate("2012:11:13 09:15:00");
		Optional<LocalDate> date = ImageCaptureDates.readCaptureDate(jpeg);
		assertTrue(date.isPresent());
		assertEquals(LocalDate.of(2012, 11, 13), date.get());
	}

	/** Minimal JPEG plus APP1 EXIF DateTimeOriginal. */
	private static byte[] jpegWithExifDate(String exifDateTime) throws Exception {
		BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
		ByteArrayOutputStream imageOut = new ByteArrayOutputStream();
		ImageIO.write(image, "jpg", imageOut);
		byte[] jpeg = imageOut.toByteArray();

		byte[] exifApp1 = buildExifApp1(exifDateTime);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.write(jpeg, 0, 2); // SOI
		out.write(exifApp1);
		out.write(jpeg, 2, jpeg.length - 2);
		return out.toByteArray();
	}

	private static byte[] buildExifApp1(String dateTime) {
		byte[] ascii = (dateTime + "\0").getBytes(StandardCharsets.US_ASCII);

		// TIFF header + IFD0 (1 entry: ExifOffset) + Exif IFD (1 entry:
		// DateTimeOriginal)
		int tiffHeader = 8;
		int ifd0Offset = 8;
		int ifd0Size = 2 + 12 + 4; // count + entry + next IFD
		int exifIfdOffset = ifd0Offset + ifd0Size;
		int exifIfdSize = 2 + 12 + 4;
		int asciiOffset = exifIfdOffset + exifIfdSize;
		int tiffLength = asciiOffset + ascii.length;

		ByteBuffer tiff = ByteBuffer.allocate(tiffLength).order(ByteOrder.BIG_ENDIAN);
		tiff.putShort((short) 0x4D4D); // MM
		tiff.putShort((short) 0x002A);
		tiff.putInt(ifd0Offset);

		// IFD0
		tiff.position(ifd0Offset);
		tiff.putShort((short) 1);
		tiff.putShort((short) 0x8769); // ExifOffset
		tiff.putShort((short) 4); // LONG
		tiff.putInt(1);
		tiff.putInt(exifIfdOffset);
		tiff.putInt(0); // next IFD

		// Exif IFD
		tiff.position(exifIfdOffset);
		tiff.putShort((short) 1);
		tiff.putShort((short) 0x9003); // DateTimeOriginal
		tiff.putShort((short) 2); // ASCII
		tiff.putInt(ascii.length);
		tiff.putInt(asciiOffset);
		tiff.putInt(0);

		tiff.position(asciiOffset);
		tiff.put(ascii);

		byte[] tiffBytes = tiff.array();
		int app1DataLength = 6 + tiffBytes.length; // Exif\0\0 + TIFF
		ByteBuffer app1 = ByteBuffer.allocate(2 + 2 + app1DataLength).order(ByteOrder.BIG_ENDIAN);
		app1.put((byte) 0xFF);
		app1.put((byte) 0xE1);
		app1.putShort((short) (app1DataLength + 2));
		app1.put("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
		app1.put(tiffBytes);
		return app1.array();
	}
}
