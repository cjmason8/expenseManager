package au.com.mason.expensemanager.dto;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class PhotoBulkMoveDto {

	private List<UUID> ids = new ArrayList<>();

	/**
	 * Top-level album folder name under the photos root. Created when it does not
	 * already exist.
	 */
	private String targetFolderName;
}
