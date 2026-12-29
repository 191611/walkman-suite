"""Application configuration and safe music-path handling."""

from __future__ import annotations

import json
import os
from dataclasses import asdict, dataclass
from pathlib import Path
from threading import RLock
from typing import Any


@dataclass(slots=True)
class AppConfig:
    music_dir: Path = Path("/music")
    data_dir: Path = Path("/data")
    port: int = 8765
    walkman_url: str = "http://192.168.123.245:8899"
    roon_dir: str = "音乐库"
    walkman_workspace_dir: str = "walkman"
    discogs_token: str = ""

    def __post_init__(self) -> None:
        self.music_dir = Path(self.music_dir).expanduser()
        self.data_dir = Path(self.data_dir).expanduser()

    @property
    def settings_path(self) -> Path:
        return self.data_dir / "settings.json"

    @property
    def database_path(self) -> Path:
        return self.data_dir / "library.db"

    @classmethod
    def from_env(cls) -> "AppConfig":
        return cls(
            music_dir=Path(os.getenv("MUSIC_DIR", "/music")),
            data_dir=Path(os.getenv("DATA_DIR", "/data")),
            port=int(os.getenv("PORT", "8765")),
            walkman_url=os.getenv("WALKMAN_URL", cls.walkman_url),
            roon_dir=os.getenv("ROON_DIR", cls.roon_dir),
            walkman_workspace_dir=os.getenv("WALKMAN_WORKSPACE_DIR", cls.walkman_workspace_dir),
            discogs_token=os.getenv("DISCOGS_TOKEN", ""),
        )

    def load_settings(self) -> "AppConfig":
        try:
            values = json.loads(self.settings_path.read_text(encoding="utf-8"))
        except (FileNotFoundError, OSError, json.JSONDecodeError):
            return self
        if not isinstance(values, dict):
            return self
        allowed = {field for field in asdict(self)}
        for key, value in values.items():
            if key in allowed:
                if key in {"music_dir", "data_dir"}:
                    value = Path(str(value))
                elif key == "port":
                    value = int(value)
                setattr(self, key, value)
        return self

    def save_settings(self, values: dict[str, Any] | None = None) -> None:
        self.data_dir.mkdir(parents=True, exist_ok=True)
        current = asdict(self)
        if values:
            current.update(values)
        serializable = {key: str(value) if isinstance(value, Path) else value for key, value in current.items()}
        temporary = self.settings_path.with_suffix(".json.tmp")
        temporary.write_text(json.dumps(serializable, ensure_ascii=False, indent=2), encoding="utf-8")
        temporary.replace(self.settings_path)

    def resolve_music_path(self, relative_path: str | Path = "") -> Path:
        """Resolve a path under MUSIC_DIR and reject traversal outside it."""
        root = self.music_dir.resolve()
        candidate = (root / Path(relative_path)).resolve()
        try:
            candidate.relative_to(root)
        except ValueError as exc:
            raise ValueError("path must remain inside MUSIC_DIR") from exc
        return candidate


_config: AppConfig | None = None
_config_lock = RLock()


def get_config() -> AppConfig:
    global _config
    with _config_lock:
        if _config is None:
            _config = AppConfig.from_env().load_settings()
        return _config


def reset_config() -> None:
    global _config
    with _config_lock:
        _config = None
