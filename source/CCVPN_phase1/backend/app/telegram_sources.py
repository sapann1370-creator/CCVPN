"""Telegram collector extension points.

Bot API and MTProto integrations are intentionally not activated in phase 1.
Keep credentials on the backend, never in the Android application.
"""

class TelegramBotCollector:
    async def collect(self):
        raise NotImplementedError(
            "Bot API collector will be enabled after BOT_TOKEN and channel access are configured."
        )

class TelegramMtprotoCollector:
    async def collect(self):
        raise NotImplementedError(
            "MTProto collector will be enabled after an authorized session is configured."
        )
