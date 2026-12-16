import sqlite3
from pathlib import Path

DB_PATH = Path(__file__).resolve().parent.parent / "ccvpn_local.db"

def connect():
    conn = sqlite3.connect(DB_PATH)
    conn.row_factory = sqlite3.Row
    return conn

def init_db():
    with connect() as db:
        db.execute("""
            CREATE TABLE IF NOT EXISTS test_results (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                config_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                ping_ms REAL,
                download_mbps REAL,
                stability REAL,
                tested_at TEXT NOT NULL
            )
        """)
