package au.com.mason.expensemanager.dto;

import java.util.ArrayList;
import java.util.List;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class PhotoUploadJobCreateDto {

	private List<String> relativePaths = new ArrayList<>();
	private String metaDataChunk;
	private boolean applyFolderFromToPhotos;
}
