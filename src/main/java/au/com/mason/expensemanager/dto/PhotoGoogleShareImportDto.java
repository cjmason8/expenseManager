package au.com.mason.expensemanager.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class PhotoGoogleShareImportDto {

	/**
	 * Google Photos share link ({@code photos.app.goo.gl/…} or
	 * {@code /share/…?key=…}).
	 */
	private String shareUrl;

	/**
	 * Destination album folder name (top-level under photos). Creates the album
	 * when it does not already exist; otherwise files are added into the existing
	 * album.
	 */
	private String folderName;

	private String metaDataChunk;
	private boolean applyFolderFromToPhotos;
}
