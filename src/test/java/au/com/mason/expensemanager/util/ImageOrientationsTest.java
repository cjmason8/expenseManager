package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Random;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

class ImageOrientationsTest {

	@Test
	void applyOrientation_rotates90Clockwise() {
		BufferedImage source = new BufferedImage(20, 10, BufferedImage.TYPE_INT_RGB);
		source.setRGB(19, 0, 0xFF0000);

		BufferedImage rotated = ImageOrientations.applyOrientation(source, 6);
		assertEquals(10, rotated.getWidth());
		assertEquals(20, rotated.getHeight());
		// (width-1, 0) -> (height-1, width-1) under EXIF orientation 6
		assertEquals(0xFF0000, rotated.getRGB(9, 19) & 0xFFFFFF);
	}

	@Test
	void normalize_leavesUprightImageUnchanged() throws Exception {
		BufferedImage source = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(source, "jpg", out);
		byte[] bytes = out.toByteArray();

		ImageOrientations.NormalizedImage normalized = ImageOrientations.normalize(bytes, "image/jpeg");
		assertFalse(normalized.changed());
		assertEquals(bytes.length, normalized.bytes().length);
	}

	@Test
	void normalize_savesRotatedPhotoAboveDefaultJpegQuality() throws Exception {
		BufferedImage source = new BufferedImage(160, 96, BufferedImage.TYPE_INT_RGB);
		Random random = new Random(1);
		for (int y = 0; y < source.getHeight(); y++) {
			for (int x = 0; x < source.getWidth(); x++) {
				source.setRGB(x, y, random.nextInt(0x1000000));
			}
		}
		ByteArrayOutputStream defaultQuality = new ByteArrayOutputStream();
		ImageIO.write(source, "jpg", defaultQuality);

		ImageOrientations.NormalizedImage normalized = ImageOrientations
			.normalize(withOrientation(defaultQuality.toByteArray(), 6), "image/jpeg");

		assertTrue(normalized.changed());
		BufferedImage upright = ImageIO.read(new ByteArrayInputStream(normalized.bytes()));
		assertEquals(96, upright.getWidth());
		assertEquals(160, upright.getHeight());
		assertTrue(normalized.bytes().length > defaultQuality.size() * 1.3);
	}

	@Test
	void rotate_turnsPhotoClockwiseAndKeepsItUpright() throws Exception {
		BufferedImage source = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < 4; y++) {
			for (int x = 0; x < 4; x++) {
				source.setRGB(x, y, 0xFF0000);
			}
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(source, "jpg", out);

		byte[] rotated = ImageOrientations.rotate(out.toByteArray(), 1);
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(rotated));
		assertEquals(20, image.getWidth());
		assertEquals(40, image.getHeight());
		// Top-left moves to the top-right corner after a clockwise turn.
		int rgb = image.getRGB(18, 1);
		assertTrue((rgb >> 16 & 0xFF) > 200 && (rgb >> 8 & 0xFF) < 60);

		BufferedImage back = ImageIO.read(new ByteArrayInputStream(ImageOrientations.rotate(rotated, 3)));
		assertEquals(40, back.getWidth());
		assertEquals(20, back.getHeight());
		assertEquals(1, ImageOrientations.readOrientation(rotated));
	}

	/** Inserts a minimal EXIF segment holding only the Orientation tag. */
	private static byte[] withOrientation(byte[] jpeg, int orientation) {
		byte[] exif = {(byte) 0xFF, (byte) 0xE1, 0, 34, 'E', 'x', 'i', 'f', 0, 0, 'M', 'M', 0, 42, 0, 0, 0, 8, 0, 1,
			0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) orientation, 0, 0, 0, 0, 0, 0};
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.write(jpeg, 0, 2);
		out.write(exif, 0, exif.length);
		out.write(jpeg, 2, jpeg.length - 2);
		return out.toByteArray();
	}

	@Test
	void isAllowedVideo_acceptsMp4AndMov() {
		assertTrue(ImageThumbnails.isAllowedVideo("video/mp4", "clip.mp4"));
		assertTrue(ImageThumbnails.isAllowedVideo(null, "clip.MP4"));
		assertTrue(ImageThumbnails.isAllowedVideo("video/quicktime", "clip.mov"));
		assertTrue(ImageThumbnails.isAllowedVideo(null, "clip.MOV"));
		assertFalse(ImageThumbnails.isAllowedVideo("video/webm", "clip.webm"));
		assertTrue(ImageThumbnails.isAllowedMedia("video/mp4", "clip.mp4"));
		assertTrue(ImageThumbnails.isAllowedMedia("video/quicktime", "clip.mov"));
	}
}
