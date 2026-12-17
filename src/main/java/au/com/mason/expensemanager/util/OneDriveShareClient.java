package au.com.mason.expensemanager.util;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Fetches media from a public OneDrive folder share ({@code 1drv.ms/f/…} or
 * OneDrive “anyone with the link” URL).
 * <p>
 * Modern personal OneDrive links no longer work against the documented
 * anonymous Shares API. This client uses the same short-lived “Badger” token
 * the web viewer obtains (undocumented; may change), then lists/downloads via
 * {@code api.onedrive.com} with {@code Authorization: Badger …}.
 */
public final class OneDriveShareClient {

	public static final String SHARES_API_ROOT = "https://api.onedrive.com/v1.0/shares/";
	public static final String BADGER_TOKEN_URL = "https://api-badgerp.svc.ms/v1.0/token";
	/** App id used by unauthenticated OneDrive web sessions. */
	public static final String BADGER_APP_ID = "5cbed6ac-a083-4e14-b191-b4ba07653de2";

	private static final Logger LOGGER = LogManager.getLogger(OneDriveShareClient.class);
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(20);
	private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(10);
	private static final int MAX_FOLDERS = 500;
	private static final int MAX_FILES = 5_000;
	private static final int MAX_PAGES = 200;

	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
		.followRedirects(HttpClient.Redirect.NORMAL).build();

	private OneDriveShareClient() {
	}

	public record ShareItem(String relativePath, String fileName, String contentType, boolean video,
		String downloadUrl) {
	}

	public record ShareFolder(String name, List<ShareItem> items) {
	}

	public record DownloadedMedia(String fileName, String contentType, byte[] bytes, boolean video) {
	}

	public record MediaProbe(String relativePath, String fileName, String contentType, boolean video,
		String downloadUrl) {
	}

	/**
	 * Lists photos/videos under a public OneDrive share (recursive). Relative paths
	 * are rooted at the shared folder (its own name is not prefixed).
	 */
	public static ShareFolder listShare(String shareUrl) throws IOException, InterruptedException {
		String url = StringUtils.trimToNull(shareUrl);
		if (url == null) {
			throw new IllegalArgumentException("OneDrive share URL is required");
		}
		if (!looksLikeOneDriveShare(url)) {
			throw new IllegalArgumentException("Not a OneDrive share link (expected 1drv.ms or onedrive.live.com)");
		}

		String badgerToken = obtainBadgerToken();
		String shareToken = encodeShareToken(url);
		JsonObject root = redeemShare(shareToken, badgerToken);
		String folderName = text(root, "name");
		if (StringUtils.isBlank(folderName)) {
			folderName = "OneDrive";
		}
		String driveId = driveIdOf(root);
		String itemId = text(root, "id");
		if (StringUtils.isBlank(driveId) || StringUtils.isBlank(itemId)) {
			throw new IOException("OneDrive share did not return a drive item id");
		}

		List<ShareItem> items = new ArrayList<>();
		collectChildren(driveId, itemId, "", items, badgerToken, 0);
		if (items.isEmpty()) {
			throw new IllegalArgumentException("No photos or videos found in the shared OneDrive folder");
		}
		if (items.size() > MAX_FILES) {
			throw new IllegalArgumentException("Shared folder has too many media files (max " + MAX_FILES + ")");
		}
		LOGGER.info("Listed {} OneDrive media item(s) from share '{}'", items.size(), folderName);
		return new ShareFolder(folderName, List.copyOf(items));
	}

	public static MediaProbe probe(ShareItem item) {
		Objects.requireNonNull(item);
		return new MediaProbe(item.relativePath(), item.fileName(), item.contentType(), item.video(),
			item.downloadUrl());
	}

	public static DownloadedMedia download(MediaProbe probe) throws IOException, InterruptedException {
		Objects.requireNonNull(probe);
		if (StringUtils.isBlank(probe.downloadUrl())) {
			throw new IllegalArgumentException("Missing OneDrive download URL for " + probe.relativePath());
		}
		HttpRequest request = HttpRequest.newBuilder(URI.create(probe.downloadUrl())).timeout(REQUEST_TIMEOUT)
			.header("User-Agent", userAgent()).GET().build();
		HttpResponse<byte[]> response = send(request, HttpResponse.BodyHandlers.ofByteArray());
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			throw new IOException(
				"OneDrive download failed HTTP " + response.statusCode() + " for " + probe.relativePath());
		}
		byte[] bytes = response.body();
		if (bytes == null || bytes.length == 0) {
			throw new IOException("Empty OneDrive download for " + probe.relativePath());
		}
		String contentType = response.headers().firstValue("Content-Type").orElse(probe.contentType());
		if (StringUtils.isBlank(contentType)) {
			contentType = probe.contentType();
		}
		String fileName = GooglePhotosShareClient.sanitizeFileName(probe.fileName());
		boolean video = ImageThumbnails.isAllowedVideo(contentType, fileName) || probe.video();
		return new DownloadedMedia(fileName, contentType, bytes, video);
	}

	/** URL-safe base64 share token prefixed with {@code u!}. */
	public static String encodeShareToken(String shareUrl) {
		String url = StringUtils.trimToEmpty(shareUrl);
		String base64 = Base64.getEncoder().encodeToString(url.getBytes(StandardCharsets.UTF_8));
		String urlSafe = base64.replace('+', '-').replace('/', '_').replaceAll("=+$", "");
		return "u!" + urlSafe;
	}

	public static boolean looksLikeOneDriveShare(String shareUrl) {
		String url = StringUtils.trimToEmpty(shareUrl).toLowerCase(Locale.ROOT);
		if (url.isEmpty()) {
			return false;
		}
		return url.contains("1drv.ms/") || url.contains("onedrive.live.com/") || url.contains("onedrive.com/")
			|| url.contains("sharepoint.com/");
	}

	static String obtainBadgerToken() throws IOException, InterruptedException {
		String body = "{\"appId\":\"" + BADGER_APP_ID + "\"}";
		HttpRequest request = HttpRequest.newBuilder(URI.create(BADGER_TOKEN_URL)).timeout(CONNECT_TIMEOUT)
			.header("Content-Type", "application/json").header("User-Agent", userAgent())
			.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
		HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			throw new IOException("OneDrive Badger token HTTP " + response.statusCode());
		}
		JsonObject json = parseRootJson(response.body());
		String token = text(json, "token");
		if (StringUtils.isBlank(token)) {
			throw new IOException("OneDrive Badger token response missing token");
		}
		return token;
	}

	static JsonObject redeemShare(String shareToken, String badgerToken) throws IOException, InterruptedException {
		URI uri = URI.create(SHARES_API_ROOT + encodePathSegment(shareToken) + "/driveItem");
		JsonObject root = getJson(uri, badgerToken, true);
		if (root.has("error")) {
			String message = text(root.getAsJsonObject("error"), "message");
			throw new IOException("OneDrive shares API error: "
				+ (StringUtils.isNotBlank(message) ? message : root.get("error").toString()));
		}
		return root;
	}

	static void collectChildren(String driveId, String itemId, String relativeParent, List<ShareItem> out,
		String badgerToken, int folderDepth) throws IOException, InterruptedException {
		if (folderDepth > MAX_FOLDERS) {
			throw new IllegalArgumentException("Shared folder nesting is too deep");
		}
		String startUrl = "https://api.onedrive.com/v1.0/drives/" + encodePathSegment(driveId) + "/items/"
			+ encodePathSegment(itemId) + "/children";
		String nextUrl = startUrl;
		int page = 0;
		while (StringUtils.isNotBlank(nextUrl)) {
			if (page++ >= MAX_PAGES) {
				LOGGER.warn("Stopped OneDrive pagination after {} pages under {}", MAX_PAGES, itemId);
				break;
			}
			JsonObject pageJson = getJson(URI.create(nextUrl), badgerToken, false);
			JsonArray children = childrenArray(pageJson);
			for (JsonElement element : children) {
				if (element == null || !element.isJsonObject()) {
					continue;
				}
				JsonObject child = element.getAsJsonObject();
				String name = text(child, "name");
				if (StringUtils.isBlank(name)) {
					continue;
				}
				String relativePath = StringUtils.isBlank(relativeParent)
					? GooglePhotosShareClient.sanitizeFileName(name)
					: relativeParent + "/" + GooglePhotosShareClient.sanitizeFileName(name);

				if (child.has("folder")) {
					String childId = text(child, "id");
					String childDriveId = driveIdOf(child);
					if (StringUtils.isBlank(childDriveId)) {
						childDriveId = driveId;
					}
					if (StringUtils.isBlank(childId)) {
						LOGGER.warn("Skipping OneDrive subfolder without id: {}", name);
						continue;
					}
					collectChildren(childDriveId, childId, relativePath, out, badgerToken, folderDepth + 1);
					continue;
				}

				if (!child.has("file")) {
					continue;
				}
				String downloadUrl = downloadUrlOf(child);
				if (StringUtils.isBlank(downloadUrl)) {
					LOGGER.warn("Skipping OneDrive file without download URL: {}", relativePath);
					continue;
				}
				String mime = null;
				if (child.get("file").isJsonObject()) {
					mime = text(child.getAsJsonObject("file"), "mimeType");
				}
				if (!ImageThumbnails.isAllowedMedia(mime, name)) {
					LOGGER.info("Skipping unsupported OneDrive file {}", relativePath);
					continue;
				}
				boolean video = ImageThumbnails.isAllowedVideo(mime, name);
				String contentType = StringUtils.isNotBlank(mime) ? mime : (video ? "video/mp4" : "image/jpeg");
				out.add(new ShareItem(relativePath, GooglePhotosShareClient.sanitizeFileName(name), contentType, video,
					downloadUrl));
				if (out.size() > MAX_FILES) {
					throw new IllegalArgumentException(
						"Shared folder has too many media files (max " + MAX_FILES + ")");
				}
			}
			nextUrl = text(pageJson, "@odata.nextLink");
		}
	}

	/** Parses a Shares/driveItem JSON body (for tests). */
	static JsonObject parseRootJson(String body) {
		if (StringUtils.isBlank(body)) {
			throw new IllegalArgumentException("Empty OneDrive API response");
		}
		JsonElement parsed = JsonParser.parseString(body);
		if (!parsed.isJsonObject()) {
			throw new IllegalArgumentException("Unexpected OneDrive API response");
		}
		return parsed.getAsJsonObject();
	}

	static JsonArray childrenArray(JsonObject pageJson) {
		if (pageJson == null) {
			return new JsonArray();
		}
		if (pageJson.has("value") && pageJson.get("value").isJsonArray()) {
			return pageJson.getAsJsonArray("value");
		}
		if (pageJson.has("children") && pageJson.get("children").isJsonArray()) {
			return pageJson.getAsJsonArray("children");
		}
		return new JsonArray();
	}

	private static JsonObject getJson(URI uri, String badgerToken, boolean redeem)
		throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT)
			.header("User-Agent", userAgent()).header("Accept", "application/json")
			.header("Authorization", "Badger " + badgerToken).GET();
		if (redeem) {
			builder.header("Prefer", "autoredeem");
		}
		HttpResponse<String> response = send(builder.build(),
			HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			throw new IOException("OneDrive API HTTP " + response.statusCode()
				+ (StringUtils.isNotBlank(response.body()) ? ": " + truncate(response.body(), 200) : ""));
		}
		return parseRootJson(response.body());
	}

	private static String driveIdOf(JsonObject item) {
		if (item == null || !item.has("parentReference") || !item.get("parentReference").isJsonObject()) {
			return null;
		}
		return text(item.getAsJsonObject("parentReference"), "driveId");
	}

	private static String downloadUrlOf(JsonObject item) {
		String url = text(item, "@content.downloadUrl");
		if (StringUtils.isNotBlank(url)) {
			return url;
		}
		return text(item, "@microsoft.graph.downloadUrl");
	}

	private static String encodePathSegment(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
	}

	private static String text(JsonObject object, String key) {
		if (object == null || key == null || !object.has(key) || object.get(key).isJsonNull()) {
			return null;
		}
		JsonElement element = object.get(key);
		if (!element.isJsonPrimitive()) {
			return null;
		}
		String value = element.getAsString();
		return StringUtils.isBlank(value) ? null : value.trim();
	}

	private static String truncate(String value, int max) {
		if (value == null || value.length() <= max) {
			return value;
		}
		return value.substring(0, max) + "…";
	}

	private static String userAgent() {
		return "Mozilla/5.0 (compatible; ExpenseManager/1.0; +local)";
	}

	private static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
		throws IOException, InterruptedException {
		return HTTP.send(request, handler);
	}
}
