"""Synthetic Java/Python wiring fixture. Never imports or enables GMS."""
from .app import create_app


class FixtureProvider:
    def complete(self, **kwargs):
        self.last_usage = {"inputTokens": 90, "outputTokens": 10}
        return {"text": "공개 자료를 확인해 주세요.", "evidenceIds": [], "screens": ["NOTICE_LIST"]}


app = create_app(FixtureProvider(), "synthetic-chat-326-loopback-only")
