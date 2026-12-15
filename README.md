# expenseManager

Spring Boot backend for expense manager (documents, photos, notifications, etc.).

## Photo / MOV playback

Browser viewing of `.mov` (especially iPhone HEVC) requires **ffmpeg** on the app host so the server can convert to H.264 MP4:

```bash
sudo apt-get update && sudo apt-get install -y ffmpeg
```

Originals are unchanged; conversion is cached as a `_playback.mp4` derivative. Download still returns the original file.

## Home Assistant webhook

`POST /webhooks/home-assistant/notifications` accepts camera battery readings and creates in-app notifications. Protect with header `X-Api-Key` matching env `HOME_ASSISTANT_WEBHOOK_API_KEY` (set in GitLab CI / Contabo deploy `.env`).
