package au.com.mason.expensemanager.dto;

import java.util.ArrayList;
import java.util.List;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class HomeAssistantNotificationRequestDto {

	/** Cameras with current battery levels. */
	private List<HomeAssistantCameraBatteryDto> cameras = new ArrayList<>();

	/**
	 * Percent at/below which a low-battery notification is created. Defaults to 10
	 * when omitted.
	 */
	private Integer lowBatteryThreshold;

	/**
	 * When true (weekly ping), also create a summary notification listing every
	 * camera even if none are low.
	 */
	private boolean weeklyReport;
}
