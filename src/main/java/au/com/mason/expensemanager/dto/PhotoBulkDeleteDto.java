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
public class PhotoBulkDeleteDto {

	private List<UUID> ids = new ArrayList<>();
}
