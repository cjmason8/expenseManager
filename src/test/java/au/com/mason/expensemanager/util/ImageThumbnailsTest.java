package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Optional;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

class ImageThumbnailsTest {

	@Test
	void isAllowedImage_acceptsJpegPngWebp() {
		assertTrue(ImageThumbnails.isAllowedImage("image/jpeg", "a.jpg"));
		assertTrue(ImageThumbnails.isAllowedImage("image/png", "a.png"));
		assertTrue(ImageThumbnails.isAllowedImage("image/webp", "a.webp"));
		assertTrue(ImageThumbnails.isAllowedImage(null, "photo.JPEG"));
		assertFalse(ImageThumbnails.isAllowedImage("image/heic", "a.heic"));
		assertFalse(ImageThumbnails.isAllowedImage("application/pdf", "a.pdf"));
		assertFalse(ImageThumbnails.isAllowedImage("video/mp4", "a.mp4"));
	}

	@Test
	void thumbnailKey_appendsSuffix() {
		assertEquals("expenseManager/photos/abc_thumb.jpg", ImageThumbnails.thumbnailKey("expenseManager/photos/abc"));
	}

	@Test
	void previewKey_appendsSuffix() {
		assertEquals("expenseManager/photos/abc_preview.jpg", ImageThumbnails.previewKey("expenseManager/photos/abc"));
	}

	@Test
	void createJpegThumbnail_shrinksLargeImage() throws Exception {
		BufferedImage source = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(source, "png", out);

		Optional<byte[]> thumb = ImageThumbnails.createJpegThumbnail(out.toByteArray());
		assertTrue(thumb.isPresent());
		assertTrue(thumb.get().length > 0);
	}
}
