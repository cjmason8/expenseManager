package au.com.mason.expensemanager.util;

import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

public final class ImageThumbnails {

	public static final int MAX_EDGE_PX = 400;
	/**
	 * Screen-sized derivative for photo viewing (much smaller than camera
	 * originals).
	 */
	public static final int PREVIEW_MAX_EDGE_PX = 1920;
	public static final String THUMB_SUFFIX = "_thumb.jpg";
	public static final String PREVIEW_SUFFIX = "_preview.jpg";
	public static final String THUMB_CONTENT_TYPE = "image/jpeg";
	public static final String PREVIEW_CONTENT_TYPE = "image/jpeg";

	private static final Set<String> ALLOWED_IMAGE_CONTENT_TYPES = Set.of("image/jpeg", "image/jpg", "image/png",
		"image/webp");

	private static final Set<String> ALLOWED_IMAGE_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp");

	private static final Set<String> ALLOWED_VIDEO_CONTENT_TYPES = Set.of("video/mp4", "video/quicktime");

	private static final Set<String> ALLOWED_VIDEO_EXTENSIONS = Set.of("mp4", "mov");

	private ImageThumbnails() {
	}

	public static boolean isAllowedImage(String contentType, String fileName) {
		return matches(contentType, fileName, ALLOWED_IMAGE_CONTENT_TYPES, ALLOWED_IMAGE_EXTENSIONS);
	}

	public static boolean isAllowedVideo(String contentType, String fileName) {
		return matches(contentType, fileName, ALLOWED_VIDEO_CONTENT_TYPES, ALLOWED_VIDEO_EXTENSIONS);
	}

	public static boolean isAllowedMedia(String contentType, String fileName) {
		return isAllowedImage(contentType, fileName) || isAllowedVideo(contentType, fileName);
	}

	private static boolean matches(String contentType, String fileName, Set<String> contentTypes,
		Set<String> extensions) {
		if (contentType != null) {
			String normalized = contentType.trim().toLowerCase(Locale.ROOT);
			int semi = normalized.indexOf(';');
			if (semi >= 0) {
				normalized = normalized.substring(0, semi).trim();
			}
			if (contentTypes.contains(normalized)) {
				return true;
			}
		}
		String extension = extensionOf(fileName);
		return extension != null && extensions.contains(extension);
	}

	public static Optional<byte[]> createJpegThumbnail(byte[] imageBytes) throws IOException {
		return createJpegDerivative(imageBytes, MAX_EDGE_PX);
	}

	public static Optional<byte[]> createJpegPreview(byte[] imageBytes) throws IOException {
		return createJpegDerivative(imageBytes, PREVIEW_MAX_EDGE_PX);
	}

	public static Optional<byte[]> createJpegDerivative(byte[] imageBytes, int maxEdgePx) throws IOException {
		BufferedImage decoded = readImage(imageBytes);
		if (decoded == null) {
			return Optional.empty();
		}
		int orientation = ImageOrientations.readOrientation(imageBytes);
		BufferedImage source = ImageOrientations.applyOrientation(decoded, orientation);
		int width = source.getWidth();
		int height = source.getHeight();
		if (width <= 0 || height <= 0) {
			return Optional.empty();
		}

		double scale = Math.min(1.0, (double) maxEdgePx / Math.max(width, height));
		int targetWidth = Math.max(1, (int) Math.round(width * scale));
		int targetHeight = Math.max(1, (int) Math.round(height * scale));

		Image scaled = source.getScaledInstance(targetWidth, targetHeight, Image.SCALE_SMOOTH);
		BufferedImage thumb = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
		Graphics2D graphics = thumb.createGraphics();
		try {
			graphics.drawImage(scaled, 0, 0, null);
		} finally {
			graphics.dispose();
		}

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		if (!ImageIO.write(thumb, "jpg", out)) {
			return Optional.empty();
		}
		return Optional.of(out.toByteArray());
	}

	public static String thumbnailKey(String originalObjectKey) {
		return derivativeKey(originalObjectKey, THUMB_SUFFIX);
	}

	public static String previewKey(String originalObjectKey) {
		return derivativeKey(originalObjectKey, PREVIEW_SUFFIX);
	}

	private static String derivativeKey(String originalObjectKey, String suffix) {
		String key = S3Keys.normalize(originalObjectKey);
		int slash = key.lastIndexOf('/');
		if (slash < 0) {
			return key + suffix;
		}
		return key.substring(0, slash + 1) + key.substring(slash + 1) + suffix;
	}

	private static BufferedImage readImage(byte[] imageBytes) throws IOException {
		try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(imageBytes))) {
			if (input == null) {
				return null;
			}
			Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
			if (!readers.hasNext()) {
				return ImageIO.read(new ByteArrayInputStream(imageBytes));
			}
			ImageReader reader = readers.next();
			try {
				reader.setInput(input, true, true);
				return reader.read(0);
			} finally {
				reader.dispose();
			}
		}
	}

	private static String extensionOf(String fileName) {
		if (fileName == null) {
			return null;
		}
		int dot = fileName.lastIndexOf('.');
		if (dot < 0 || dot == fileName.length() - 1) {
			return null;
		}
		return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
	}
}
