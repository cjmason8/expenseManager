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
	 * Destination album folder name (top-level under photos). Creates a new album
	 * by default; Camping name collisions get a month-year suffix, other names get
	 * Part numbers. Set {@link #mergeIntoExisting} to add into an existing album
	 * instead.
	 */
	private String folderName;

	/**
	 * When true and {@link #folderName} already exists, files are added into that
	 * album. When false (default), a colliding or related Camping name is
	 * disambiguated with a date suffix and other names with Part numbers (and the
	 * existing plain folder may be renamed).
	 */
	private boolean mergeIntoExisting;

	private String metaDataChunk;
	private boolean applyFolderFromToPhotos;
}
