from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from uuid import uuid4
from datetime import datetime, timezone
from .database import init_db, connect
from .schemas import CollectorRunResponse, TestResultIn

app = FastAPI(
    title="CCVPN Local API",
    version="0.1.0",
    description="Local development API for CCVPN. No live VPN configs are bundled."
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],  # Local development only; restrict in production.
    allow_credentials=False,
    allow_methods=["*"],
    allow_headers=["*"],
)

@app.on_event("startup")
def startup():
    init_db()

@app.get("/health")
def health():
    return {"ok": True, "service": "ccvpn-local-api", "version": "0.1.0"}

@app.get("/api/v1/app/bootstrap")
def bootstrap():
    return {
        "app_name": "CCVPN",
        "api_version": "v1",
        "minimum_app_version": "0.1.0",
        "supported_protocols": [
            "VLESS", "VMess", "Trojan", "Shadowsocks", "Hysteria2",
            "TUIC", "WireGuard", "OpenVPN", "SOCKS"
        ],
        "ranking_scope": "device",
        "live_collection_enabled": False
    }

@app.get("/api/v1/countries")
def countries():
    # Countries are catalog entries, not claims that working servers exist there.
    return {"items": [
        {"code": "DE", "name_fa": "آلمان", "flag": "🇩🇪", "server_count": 0},
        {"code": "NL", "name_fa": "هلند", "flag": "🇳🇱", "server_count": 0},
        {"code": "FI", "name_fa": "فنلاند", "flag": "🇫🇮", "server_count": 0},
        {"code": "US", "name_fa": "آمریکا", "flag": "🇺🇸", "server_count": 0},
        {"code": "FR", "name_fa": "فرانسه", "flag": "🇫🇷", "server_count": 0},
        {"code": "GB", "name_fa": "انگلستان", "flag": "🇬🇧", "server_count": 0}
    ]}

@app.get("/api/v1/configs/top100")
def top100(country: str | None = None, protocol: str | None = None):
    return {
        "items": [],
        "total": 0,
        "message": "هنوز کانفیگ واقعی جمع‌آوری و آزمایش نشده است."
    }

@app.get("/api/v1/collector/status")
def collector_status():
    return {
        "status": "idle",
        "sources_total": 0,
        "sources_processed": 0,
        "configs_found": 0,
        "duplicates_removed": 0,
        "validated": 0,
        "failed": 0,
        "last_run": None,
        "telegram_bot_enabled": False,
        "telegram_mtproto_enabled": False
    }

@app.post("/api/v1/collector/run", response_model=CollectorRunResponse)
def collector_run():
    # Queue orchestration will be added with source registry and safe fetch workers.
    return CollectorRunResponse(
        job_id=f"local-{uuid4()}",
        status="queued",
        message="در فاز اول فقط درخواست ثبت شد؛ موتور جمع‌آوری هنوز فعال نشده است."
    )

@app.post("/api/v1/tests/results")
def submit_test_result(payload: TestResultIn):
    with connect() as db:
        db.execute(
            """INSERT INTO test_results
            (config_id, device_id, ping_ms, download_mbps, stability, tested_at)
            VALUES (?, ?, ?, ?, ?, ?)""",
            (
                payload.config_id, payload.device_id, payload.ping_ms,
                payload.download_mbps, payload.stability, payload.tested_at.isoformat()
            )
        )
    return {"saved": True}

@app.get("/api/v1/tests/summary")
def test_summary():
    with connect() as db:
        row = db.execute(
            "SELECT COUNT(*) AS count FROM test_results"
        ).fetchone()
    return {"results_count": row["count"]}
