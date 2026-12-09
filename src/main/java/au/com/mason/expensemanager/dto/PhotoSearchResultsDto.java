package au.com.mason.expensemanager.dto;

import java.util.ArrayList;
import java.util.List;

public class PhotoSearchResultsDto {

	private List<DocumentDto> folders = new ArrayList<>();
	private List<DocumentDto> photos = new ArrayList<>();
	private List<DocumentDto> videos = new ArrayList<>();

	public PhotoSearchResultsDto() {
	}

	public PhotoSearchResultsDto(List<DocumentDto> folders, List<DocumentDto> photos) {
		this(folders, photos, new ArrayList<>());
	}

	public PhotoSearchResultsDto(List<DocumentDto> folders, List<DocumentDto> photos, List<DocumentDto> videos) {
		this.folders = folders != null ? folders : new ArrayList<>();
		this.photos = photos != null ? photos : new ArrayList<>();
		this.videos = videos != null ? videos : new ArrayList<>();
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

	public List<DocumentDto> getVideos() {
		return videos;
	}

	public void setVideos(List<DocumentDto> videos) {
		this.videos = videos;
	}
}
