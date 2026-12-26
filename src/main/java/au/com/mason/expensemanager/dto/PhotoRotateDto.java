package au.com.mason.expensemanager.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Rotate a photo in place: 90, -90 or 180 degrees. */
@Getter
@Setter
@NoArgsConstructor
public class PhotoRotateDto {

	private int degrees;

}
