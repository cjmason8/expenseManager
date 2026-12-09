package au.com.mason.expensemanager.dto;

import java.util.ArrayList;
import java.util.List;

public class PhotoSearchResultsDto {

	private List<DocumentDto> folders = new ArrayList<>();
	private List<DocumentDto> photos = new ArrayList<>();

	public PhotoSearchResultsDto() {
	}

	public PhotoSearchResultsDto(List<DocumentDto> folders, List<DocumentDto> photos) {
		this.folders = folders;
		this.photos = photos;
	}

	public List<DocumentDto> getFolders() {
		return folders;
	}

	public void setFolders(List<DocumentDto> folders) {
		this.folders = folders;
	}

	public List<DocumentDto> getPhotos() {
		return photos;
	}

	public void setPhotos(List<DocumentDto> photos) {
		this.photos = photos;
	}
}
