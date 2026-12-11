package au.com.mason.expensemanager.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class HomeAssistantCameraBatteryDto {

	private String name;
	private Integer batteryPercent;
}
