package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;

import org.junit.jupiter.api.Test;

class GooglePhotosShareClientTest {

	@Test
	void tryParseShareUri_readsAlbumIdAndKey() {
		URI uri = URI.create("https://photos.google.com/share/AF1QipExampleAlbumId?key=UmtnExampleKey");

		GooglePhotosShareClient.ResolvedShare resolved = GooglePhotosShareClient.tryParseShareUri(uri);

		assertNotNull(resolved);
		assertEquals("AF1QipExampleAlbumId", resolved.albumId());
		assertEquals("UmtnExampleKey", resolved.key());
	}

	@Test
	void sanitizeFolderName_rejectsBlankAndPathSeparators() {
		assertEquals("Spike trip", GooglePhotosShareClient.sanitizeFolderName("  Spike/trip  "));
		assertThrows(IllegalArgumentException.class, () -> GooglePhotosShareClient.sanitizeFolderName("   "));
	}

	@Test
	void fileNameFromContentDisposition_parsesQuotedName() {
		assertEquals("20261029_093222.jpg",
			GooglePhotosShareClient.fileNameFromContentDisposition("attachment;filename=\"20261029_093222.jpg\""));
	}

	@Test
	void parseBatchExecute_readsItemsAndTitle() {
		String itemJson = "[\"AF1QipItem1\",[\"https://lh3.googleusercontent.com/pw/abc\",4000,3000]]";
		String payload = "[null,[" + itemJson + "],null,[\"AF1QipAlbum\",\"Beach day\"]]";
		String body = ")]}'\n" + "[[\"wrb.fr\",\"snAcKc\"," + quoteJson(payload) + "]]";

		GooglePhotosShareClient.PageResult page = GooglePhotosShareClient.parseBatchExecute(body);

		assertEquals("Beach day", page.title());
		assertEquals(1, page.items().size());
		assertEquals("AF1QipItem1", page.items().get(0).id());
		assertTrue(page.items().get(0).baseUrl().startsWith("https://lh3.googleusercontent.com/"));
	}

	private static String quoteJson(String json) {
		return "\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
	}
}
