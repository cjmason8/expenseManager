package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

class OneDriveShareClientTest {

	@Test
	void encodeShareToken_isUrlSafeBase64WithUPrefix() {
		String token = OneDriveShareClient.encodeShareToken("https://1drv.ms/f/s!AtuAM_NacwVahiFpuMGS_BiQCwWu");

		assertTrue(token.startsWith("u!"));
		assertFalse(token.contains("+"));
		assertFalse(token.contains("/"));
		assertFalse(token.contains("="));
		assertEquals("u!aHR0cHM6Ly8xZHJ2Lm1zL2YvcyFBdHVBTV9OYWN3VmFoaUZwdU1HU19CaVFDd1d1", token);
	}

	@Test
	void looksLikeOneDriveShare_acceptsCommonHosts() {
		assertTrue(OneDriveShareClient.looksLikeOneDriveShare(
			"https://1drv.ms/f/c/704d22319e69a9a2/IgCiqWmeMSJNIIBwpgIAAAAAAVMpzfe1PXz0M3rR7UHz58c?e=uDhZv7"));
		assertTrue(OneDriveShareClient.looksLikeOneDriveShare("https://onedrive.live.com/redir?resid=abc"));
		assertFalse(OneDriveShareClient.looksLikeOneDriveShare("https://photos.app.goo.gl/abc"));
	}

	@Test
	void childrenArray_readsValueOrChildren() {
		JsonObject withValue = OneDriveShareClient.parseRootJson("""
			{ "value": [ { "name": "a.jpg" } ] }
			""");
		JsonArray valueKids = OneDriveShareClient.childrenArray(withValue);
		assertEquals(1, valueKids.size());
		assertEquals("a.jpg", valueKids.get(0).getAsJsonObject().get("name").getAsString());

		JsonObject withChildren = OneDriveShareClient.parseRootJson("""
			{ "children": [ { "name": "b.jpg" } ] }
			""");
		JsonArray childKids = OneDriveShareClient.childrenArray(withChildren);
		assertEquals(1, childKids.size());
		assertEquals("b.jpg", childKids.get(0).getAsJsonObject().get("name").getAsString());
	}

	@Test
	void parseRootJson_readsFolderName() {
		JsonObject root = OneDriveShareClient.parseRootJson("""
			{ "name": "08082015", "id": "abc", "parentReference": { "driveId": "drive1" } }
			""");
		assertEquals("08082015", root.get("name").getAsString());
	}
}
