"""Switch platform for ClockHub."""

from __future__ import annotations

from typing import Any

from homeassistant.components.switch import SwitchEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.update_coordinator import CoordinatorEntity

from .api import ClockHubError
from .const import DOMAIN
from .coordinator import ClockHubCoordinator


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    coordinator: ClockHubCoordinator = hass.data[DOMAIN][entry.entry_id]
    async_add_entities(
        [
            ClockHubAudioReleaseSwitch(coordinator),
            ClockHubScreenSleepSwitch(coordinator),
            ClockHubNightModeSwitch(coordinator),
        ]
    )


class ClockHubAudioReleaseSwitch(CoordinatorEntity[ClockHubCoordinator], SwitchEntity):
    """Switch to disable/restore classic Bluetooth audio profiles (A2DP/HFP)."""

    _attr_has_entity_name = True
    _attr_name = "禁用蓝牙音频"
    _attr_icon = "mdi:bluetooth-off"

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_audio_release"
        self._attr_device_info = coordinator.device_info

    @property
    def is_on(self) -> bool | None:
        return self.coordinator.data.get("bluetooth", {}).get("audio_released")

    async def async_turn_on(self, **kwargs: Any) -> None:
        await self._set_state("release")

    async def async_turn_off(self, **kwargs: Any) -> None:
        await self._set_state("restore")

    async def _set_state(self, state: str) -> None:
        try:
            await self.coordinator.client.async_post(
                "/api/clockhub/bluetooth/audio",
                params={"state": state},
            )
        except ClockHubError as err:
            raise HomeAssistantError(str(err)) from err
        await self.coordinator.async_request_refresh()


class ClockHubScreenSleepSwitch(CoordinatorEntity[ClockHubCoordinator], SwitchEntity):
    """Switch to force/release deep-sleep blackout on ClockHub."""

    _attr_has_entity_name = True
    _attr_name = "强制深度休眠"
    _attr_icon = "mdi:sleep"

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_screen_sleep"
        self._attr_device_info = coordinator.device_info

    @property
    def is_on(self) -> bool | None:
        return self.coordinator.data.get("screen", {}).get("sleep_override") is True

    async def async_turn_on(self, **kwargs: Any) -> None:
        await self._set_state("sleep")

    async def async_turn_off(self, **kwargs: Any) -> None:
        await self._set_state("auto")

    async def _set_state(self, state: str) -> None:
        try:
            await self.coordinator.client.async_post(
                "/api/clockhub/screen/sleep",
                params={"state": state},
            )
        except ClockHubError as err:
            raise HomeAssistantError(str(err)) from err
        await self.coordinator.async_request_refresh()


class ClockHubNightModeSwitch(CoordinatorEntity[ClockHubCoordinator], SwitchEntity):
    """Switch to force/release night mode on ClockHub."""

    _attr_has_entity_name = True
    _attr_name = "强制夜间模式"
    _attr_icon = "mdi:weather-night"

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_screen_night"
        self._attr_device_info = coordinator.device_info

    @property
    def is_on(self) -> bool | None:
        return self.coordinator.data.get("screen", {}).get("night_override") is True

    async def async_turn_on(self, **kwargs: Any) -> None:
        await self._set_state("on")

    async def async_turn_off(self, **kwargs: Any) -> None:
        await self._set_state("auto")

    async def _set_state(self, state: str) -> None:
        try:
            await self.coordinator.client.async_post(
                "/api/clockhub/screen/night",
                params={"state": state},
            )
        except ClockHubError as err:
            raise HomeAssistantError(str(err)) from err
        await self.coordinator.async_request_refresh()
