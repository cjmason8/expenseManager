package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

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
