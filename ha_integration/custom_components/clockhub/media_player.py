"""Media player platform for ClockHub."""

from __future__ import annotations

from datetime import datetime, timezone
from typing import Any

from homeassistant.components.media_player import (
    MediaPlayerDeviceClass,
    MediaPlayerEntity,
    MediaPlayerEntityFeature,
    MediaPlayerState,
    MediaType,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.update_coordinator import CoordinatorEntity

from .api import ClockHubError
from .const import DOMAIN
from .coordinator import ClockHubCoordinator

DEFAULT_UNMUTE_PERCENT = 30


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    """Set up ClockHub media player entity."""
    coordinator: ClockHubCoordinator = hass.data[DOMAIN][entry.entry_id]
    async_add_entities([ClockHubMediaPlayer(coordinator)])


class ClockHubMediaPlayer(CoordinatorEntity[ClockHubCoordinator], MediaPlayerEntity):
    """Represents the active Android media session and music apps bridged by ClockHub."""

    _attr_has_entity_name = True
    _attr_name = "媒体播放器"
    _attr_icon = "mdi:music-box-multiple"
    _attr_device_class = MediaPlayerDeviceClass.SPEAKER
    _attr_supported_features = (
        MediaPlayerEntityFeature.PLAY
        | MediaPlayerEntityFeature.PAUSE
        | MediaPlayerEntityFeature.STOP
        | MediaPlayerEntityFeature.NEXT_TRACK
        | MediaPlayerEntityFeature.PREVIOUS_TRACK
        | MediaPlayerEntityFeature.VOLUME_SET
        | MediaPlayerEntityFeature.VOLUME_STEP
        | MediaPlayerEntityFeature.VOLUME_MUTE
        | MediaPlayerEntityFeature.SEEK
        | MediaPlayerEntityFeature.SELECT_SOURCE
    )

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_media_player"
        self._attr_device_info = coordinator.device_info
        self._pre_mute_percent: int = DEFAULT_UNMUTE_PERCENT

    @property
    def _media(self) -> dict[str, Any]:
        return (self.coordinator.data or {}).get("media") or {}

    @property
    def _audio(self) -> dict[str, Any]:
        return (self.coordinator.data or {}).get("audio") or {}

    @property
    def _sources(self) -> list[dict[str, str]]:
        raw = self._media.get("sources")
        if not isinstance(raw, list):
            return []
        result: list[dict[str, str]] = []
        for item in raw:
            if isinstance(item, dict):
                src_id = str(item.get("id") or "").strip()
                src_name = str(item.get("name") or src_id).strip()
                if src_id and src_name:
                    result.append({"id": src_id, "name": src_name})
        return result

    @property
    def state(self) -> MediaPlayerState:
        media = self._media
        if media.get("playing"):
            return MediaPlayerState.PLAYING
        if media.get("available"):
            return MediaPlayerState.PAUSED
        return MediaPlayerState.IDLE

    @property
    def media_content_type(self) -> MediaType | None:
        if self._media.get("available") or self._media.get("playing"):
            return MediaType.MUSIC
        return None

    @property
    def media_title(self) -> str | None:
        title = self._media.get("title")
        return str(title) if title else None

    @property
    def media_artist(self) -> str | None:
        artist = self._media.get("artist")
        return str(artist) if artist else None

    @property
    def app_id(self) -> str | None:
        app = self._media.get("app")
        return str(app) if app else None

    @property
    def app_name(self) -> str | None:
        app = self.app_id
        if not app:
            return None
        for src in self._sources:
            if src["id"] == app:
                return src["name"]
        return app

    @property
    def source(self) -> str | None:
        return self.app_name

    @property
    def source_list(self) -> list[str] | None:
        names = [src["name"] for src in self._sources]
        current = self.source
        if current and current not in names:
            names.append(current)
        return names or None

    @property
    def media_duration(self) -> int | None:
        raw = self._media.get("duration_ms")
        if isinstance(raw, (int, float)) and raw > 0:
            return int(raw // 1000)
        return None

    @property
    def media_position(self) -> int | None:
        raw = self._media.get("position_ms")
        if isinstance(raw, (int, float)) and (raw > 0 or self.media_duration is not None):
            return int(max(0, raw) // 1000)
        return None

    @property
    def media_position_updated_at(self) -> datetime | None:
        raw = self._media.get("position_updated_at_ms")
        if isinstance(raw, (int, float)) and raw > 0:
            return datetime.fromtimestamp(raw / 1000.0, tz=timezone.utc)
        return None

    @property
    def media_image_hash(self) -> str | None:
        art_hash = self._media.get("artwork_hash")
        return str(art_hash) if art_hash else None

    @property
    def volume_level(self) -> float | None:
        percent = self._audio.get("percent")
        if isinstance(percent, (int, float)):
            if percent > 0:
                self._pre_mute_percent = int(round(percent))
            return max(0.0, min(1.0, float(percent) / 100.0))
        return None

    @property
    def is_volume_muted(self) -> bool | None:
        muted = self._audio.get("muted")
        if isinstance(muted, bool):
            return muted
        return None

    async def async_get_media_image(self) -> tuple[bytes | None, str | None]:
        if not self.media_image_hash:
            return None, None
        try:
            result = await self.coordinator.client.async_get_bytes("/api/clockhub/media/artwork")
        except ClockHubError:
            return None, None
        if result is None:
            return None, None
        return result

    async def _async_post_and_refresh(
        self,
        path: str,
        params: dict[str, Any] | None = None,
        json_body: dict[str, Any] | None = None,
    ) -> None:
        try:
            await self.coordinator.client.async_post(path, params=params, json_body=json_body)
        except ClockHubError as err:
            raise HomeAssistantError(str(err)) from err
        await self.coordinator.async_request_refresh()

    async def async_media_play(self) -> None:
        await self._async_post_and_refresh("/api/clockhub/media/play")

    async def async_media_pause(self) -> None:
        await self._async_post_and_refresh("/api/clockhub/media/pause")

    async def async_media_play_pause(self) -> None:
        await self._async_post_and_refresh("/api/clockhub/media/playpause")

    async def async_media_stop(self) -> None:
        await self._async_post_and_refresh("/api/clockhub/media/stop")

    async def async_media_next_track(self) -> None:
        await self._async_post_and_refresh("/api/clockhub/media/next")

    async def async_media_previous_track(self) -> None:
        await self._async_post_and_refresh("/api/clockhub/media/previous")

    async def async_media_seek(self, position: float) -> None:
        pos_ms = int(max(0.0, position) * 1000)
        await self._async_post_and_refresh(
            "/api/clockhub/media/seek",
            params={"position_ms": pos_ms},
        )

    async def async_set_volume_level(self, volume: float) -> None:
        percent = int(round(max(0.0, min(1.0, volume)) * 100))
        if percent > 0:
            self._pre_mute_percent = percent
        await self._async_post_and_refresh(
            "/api/clockhub/volume",
            params={"value": percent},
        )

    async def async_volume_up(self) -> None:
        await self._async_post_and_refresh("/api/clockhub/volume", params={"step": 1})

    async def async_volume_down(self) -> None:
        await self._async_post_and_refresh("/api/clockhub/volume", params={"step": -1})

    async def async_mute_volume(self, mute: bool) -> None:
        if mute:
            current = self._audio.get("percent")
            if isinstance(current, (int, float)) and current > 0:
                self._pre_mute_percent = int(round(current))
            target = 0
        else:
            target = self._pre_mute_percent if self._pre_mute_percent > 0 else DEFAULT_UNMUTE_PERCENT
        await self._async_post_and_refresh(
            "/api/clockhub/volume",
            params={"value": target},
        )

    async def async_select_source(self, source: str) -> None:
        target = source
        for src in self._sources:
            if src["name"] == source or src["id"] == source:
                target = src["id"]
                break
        await self._async_post_and_refresh(
            "/api/clockhub/media/source",
            json_body={"source": target, "auto_play": True},
        )
