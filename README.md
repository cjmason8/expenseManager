# expenseManager

Spring Boot backend for expense manager (documents, photos, notifications, etc.).

## Home Assistant webhook

`POST /webhooks/home-assistant/notifications` accepts camera battery readings and creates in-app notifications. Protect with header `X-Api-Key` matching env `HOME_ASSISTANT_WEBHOOK_API_KEY` (set in GitLab CI / Contabo deploy `.env`).
