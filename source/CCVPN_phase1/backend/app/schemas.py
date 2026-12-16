from pydantic import BaseModel, Field
from typing import Optional, Literal
from datetime import datetime, timezone

class CollectorRunResponse(BaseModel):
    job_id: str
    status: Literal["queued", "running", "completed", "failed"]
    message: str

class TestResultIn(BaseModel):
    config_id: str = Field(min_length=1, max_length=100)
    device_id: str = Field(min_length=1, max_length=100)
    ping_ms: Optional[float] = Field(default=None, ge=0, le=60000)
    download_mbps: Optional[float] = Field(default=None, ge=0, le=100000)
    stability: Optional[float] = Field(default=None, ge=0, le=100)
    tested_at: datetime = Field(default_factory=lambda: datetime.now(timezone.utc))
