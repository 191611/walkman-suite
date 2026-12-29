"""Thread-safe background job tracking."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timezone
from threading import Event, RLock
from typing import Any, Callable
from uuid import uuid4


@dataclass
class Job:
    id: str
    name: str
    status: str = "queued"
    progress: float = 0.0
    message: str = ""
    result: Any = None
    cancel_event: Event = field(default_factory=Event, repr=False)
    error: str | None = None
    created_at: str = field(default_factory=lambda: datetime.now(timezone.utc).isoformat())

    def update(self, **changes: Any) -> None:
        for key, value in changes.items():
            if key == "progress":
                value = max(0.0, min(100.0, float(value)))
            if hasattr(self, key):
                setattr(self, key, value)

    def as_dict(self) -> dict[str, Any]:
        return {"id": self.id, "name": self.name, "status": self.status, "progress": self.progress,
                "message": self.message, "result": self.result, "error": self.error,
                "created_at": self.created_at, "cancelled": self.cancel_event.is_set()}


class JobManager:
    def __init__(self) -> None:
        self._jobs: dict[str, Job] = {}
        self._lock = RLock()

    def create_job(self, name: str, result: Any = None) -> Job:
        job = Job(id=uuid4().hex, name=name, result=result)
        with self._lock:
            self._jobs[job.id] = job
        return job

    def update_job(self, job_id: str, **changes: Any) -> Job:
        with self._lock:
            job = self._jobs[job_id]
            for key, value in changes.items():
                if key == "progress":
                    value = max(0.0, min(100.0, float(value)))
                if hasattr(job, key):
                    setattr(job, key, value)
            return job

    def run(self, name: str, target: Callable[[Job], Any]) -> Job:
        from threading import Thread

        job = self.create_job(name)

        def worker() -> None:
            self.update_job(job.id, status="running")
            try:
                result = target(job)
                if job.cancel_event.is_set():
                    self.update_job(job.id, status="cancelled", result=result)
                else:
                    self.update_job(job.id, status="completed", progress=100.0, result=result)
            except Exception as exc:
                self.update_job(job.id, status="failed", error=str(exc), message=str(exc))

        Thread(target=worker, name=f"job-{job.id[:8]}", daemon=True).start()
        return job

    def cancel_job(self, job_id: str) -> bool:
        with self._lock:
            job = self._jobs.get(job_id)
            if job is None:
                return False
            job.cancel_event.set()
            if job.status == "queued":
                job.status = "cancelled"
            return True

    def get_job(self, job_id: str) -> Job | None:
        with self._lock:
            return self._jobs.get(job_id)

    def list_jobs(self) -> list[Job]:
        with self._lock:
            return list(self._jobs.values())
