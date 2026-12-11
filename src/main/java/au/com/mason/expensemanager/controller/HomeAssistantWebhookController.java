package au.com.mason.expensemanager.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import au.com.mason.expensemanager.domain.Notification;
import au.com.mason.expensemanager.dto.HomeAssistantCameraBatteryDto;
import au.com.mason.expensemanager.dto.HomeAssistantNotificationRequestDto;
import au.com.mason.expensemanager.dto.StatusResponseDto;
import au.com.mason.expensemanager.service.NotificationService;

/**
 * Unauthenticated (Cognito) webhook for Home Assistant. Protected by a shared
 * API key in {@code X-Api-Key}. Accepts camera battery readings and creates app
 * notifications for low batteries and optional weekly summaries.
 */
@RestController
public class HomeAssistantWebhookController {

	private static final Logger LOGGER = LogManager.getLogger(HomeAssistantWebhookController.class);
	private static final int DEFAULT_LOW_BATTERY_THRESHOLD = 10;

	private final NotificationService notificationService;
	private final String configuredApiKey;

	public HomeAssistantWebhookController(NotificationService notificationService,
		@Value("${app.webhooks.home-assistant.api-key:}") String configuredApiKey) {
		this.notificationService = notificationService;
		this.configuredApiKey = configuredApiKey == null ? "" : configuredApiKey.trim();
	}

	@PostMapping(value = "/webhooks/home-assistant/notifications", produces = "application/json", consumes = "application/json")
	ResponseEntity<StatusResponseDto> createNotification(
		@RequestHeader(value = "X-Api-Key", required = false) String apiKey,
		@RequestBody HomeAssistantNotificationRequestDto request) {
		LOGGER.info("entering HomeAssistantWebhookController createNotification");

		if (!isAuthorized(apiKey)) {
			LOGGER.warn("Home Assistant webhook rejected — missing or invalid API key");
			return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
		}

		List<HomeAssistantCameraBatteryDto> cameras = normalizeCameras(request);
		int threshold = resolveThreshold(request);
		boolean weeklyReport = request != null && request.isWeeklyReport();

		List<HomeAssistantCameraBatteryDto> lowBatteries = cameras.stream()
			.filter(camera -> camera.getBatteryPercent() <= threshold)
			.sorted(Comparator.comparing(HomeAssistantCameraBatteryDto::getBatteryPercent)
				.thenComparing(c -> c.getName().toLowerCase(Locale.ROOT)))
			.toList();

		int created = 0;
		if (!lowBatteries.isEmpty()) {
			createNotificationMessage(formatLowBatteryMessage(lowBatteries, threshold));
			created++;
		}
		if (weeklyReport) {
			createNotificationMessage(formatWeeklyReportMessage(cameras, lowBatteries.size(), threshold));
			created++;
		}

		LOGGER.info(
			"leaving HomeAssistantWebhookController createNotification - cameras={} low={} weekly={} created={}",
			cameras.size(), lowBatteries.size(), weeklyReport, created);
		return ResponseEntity.ok(new StatusResponseDto(created == 0 ? "ok-none" : "ok-" + created));
	}

	private List<HomeAssistantCameraBatteryDto> normalizeCameras(HomeAssistantNotificationRequestDto request) {
		if (request == null || request.getCameras() == null || request.getCameras().isEmpty()) {
			throw new IllegalArgumentException("cameras is required and must not be empty");
		}

		List<HomeAssistantCameraBatteryDto> normalized = new ArrayList<>();
		for (HomeAssistantCameraBatteryDto camera : request.getCameras()) {
			if (camera == null) {
				continue;
			}
			if (StringUtils.isBlank(camera.getName())) {
				throw new IllegalArgumentException("each camera requires a name");
			}
			if (camera.getBatteryPercent() == null) {
				throw new IllegalArgumentException("each camera requires batteryPercent");
			}
			int percent = camera.getBatteryPercent();
			if (percent < 0 || percent > 100) {
				throw new IllegalArgumentException(
					"batteryPercent must be between 0 and 100 for camera " + camera.getName().trim());
			}
			HomeAssistantCameraBatteryDto copy = new HomeAssistantCameraBatteryDto();
			copy.setName(camera.getName().trim());
			copy.setBatteryPercent(percent);
			normalized.add(copy);
		}
		if (normalized.isEmpty()) {
			throw new IllegalArgumentException("cameras is required and must not be empty");
		}
		normalized.sort(Comparator.comparing((HomeAssistantCameraBatteryDto c) -> c.getName().toLowerCase(Locale.ROOT))
			.thenComparing(HomeAssistantCameraBatteryDto::getBatteryPercent));
		return normalized;
	}

	private static int resolveThreshold(HomeAssistantNotificationRequestDto request) {
		if (request == null || request.getLowBatteryThreshold() == null) {
			return DEFAULT_LOW_BATTERY_THRESHOLD;
		}
		int threshold = request.getLowBatteryThreshold();
		if (threshold < 0 || threshold > 100) {
			throw new IllegalArgumentException("lowBatteryThreshold must be between 0 and 100");
		}
		return threshold;
	}

	private void createNotificationMessage(String message) {
		Notification notification = new Notification();
		notification.setMessage(message);
		notificationService.create(notification);
	}

	private static String formatLowBatteryMessage(List<HomeAssistantCameraBatteryDto> lowBatteries, int threshold) {
		String details = lowBatteries.stream().map(c -> c.getName() + " " + c.getBatteryPercent() + "%")
			.collect(Collectors.joining(", "));
		if (lowBatteries.size() == 1) {
			return "Low camera battery (≤" + threshold + "%): " + details;
		}
		return "Low camera batteries (≤" + threshold + "%): " + details;
	}

	private static String formatWeeklyReportMessage(List<HomeAssistantCameraBatteryDto> cameras, int lowCount,
		int threshold) {
		String details = cameras.stream().map(c -> c.getName() + " " + c.getBatteryPercent() + "%")
			.collect(Collectors.joining(", "));
		String prefix = "Weekly camera battery report";
		if (lowCount > 0) {
			return prefix + " — " + lowCount + " at/below " + threshold + "%: " + details;
		}
		return prefix + " — all above " + threshold + "%: " + details;
	}

	private boolean isAuthorized(String providedApiKey) {
		if (StringUtils.isBlank(configuredApiKey)) {
			LOGGER.error("Home Assistant webhook API key is not configured");
			return false;
		}
		if (StringUtils.isBlank(providedApiKey)) {
			return false;
		}
		byte[] expected = configuredApiKey.getBytes(StandardCharsets.UTF_8);
		byte[] actual = providedApiKey.trim().getBytes(StandardCharsets.UTF_8);
		return MessageDigest.isEqual(expected, actual);
	}
}
