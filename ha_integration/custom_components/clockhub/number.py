"""Number platform for ClockHub."""

from __future__ import annotations

from homeassistant.components.number import NumberEntity, NumberMode
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import PERCENTAGE, UnitOfTime
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.restore_state import RestoreEntity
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
            ClockHubVolumeNumber(coordinator),
            ClockHubScreenBrightnessNumber(coordinator),
            ClockHubBleDurationNumber(coordinator),
        ]
    )


class ClockHubVolumeNumber(CoordinatorEntity[ClockHubCoordinator], NumberEntity):
    """Media volume slider (0-100%)."""

    _attr_has_entity_name = True
    _attr_name = "媒体音量调节"
    _attr_icon = "mdi:volume-medium"
    _attr_native_min_value = 0
    _attr_native_max_value = 100
    _attr_native_step = 5
    _attr_native_unit_of_measurement = PERCENTAGE
    _attr_mode = NumberMode.SLIDER

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_volume_set"
        self._attr_device_info = coordinator.device_info

    @property
    def native_value(self) -> float | None:
        val = self.coordinator.data.get("audio", {}).get("percent")
        return float(val) if val is not None else None

    async def async_set_native_value(self, value: float) -> None:
        try:
            await self.coordinator.client.async_post(
                "/api/clockhub/volume",
                params={"percent": int(round(value))},
            )
        except ClockHubError as err:
            raise HomeAssistantError(str(err)) from err
        await self.coordinator.async_request_refresh()


class ClockHubBleDurationNumber(CoordinatorEntity[ClockHubCoordinator], RestoreEntity, NumberEntity):
    """BLE advertising duration in milliseconds (1000-15000)."""

    _attr_has_entity_name = True
    _attr_name = "BLE 广播时长"
    _attr_icon = "mdi:timer-outline"
    _attr_native_min_value = 1000
    _attr_native_max_value = 15000
    _attr_native_step = 500
    _attr_native_unit_of_measurement = UnitOfTime.MILLISECONDS
    _attr_mode = NumberMode.BOX

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_ble_duration_ms"
        self._attr_device_info = coordinator.device_info

    async def async_added_to_hass(self) -> None:
        await super().async_added_to_hass()
        if (last := await self.async_get_last_state()) is not None:
            try:
                val = int(float(last.state))
                self.coordinator.ble_draft.duration_ms = max(1000, min(15000, val))
            except (ValueError, TypeError):
                pass

    @property
    def native_value(self) -> float:
        return float(self.coordinator.ble_draft.duration_ms)

    async def async_set_native_value(self, value: float) -> None:
        self.coordinator.ble_draft.duration_ms = max(1000, min(15000, int(round(value))))
        self.async_write_ha_state()


class ClockHubScreenBrightnessNumber(CoordinatorEntity[ClockHubCoordinator], NumberEntity):
    """Screen brightness slider (1-100%)."""

    _attr_has_entity_name = True
    _attr_name = "屏幕亮度调节"
    _attr_icon = "mdi:brightness-6"
    _attr_native_min_value = 1
    _attr_native_max_value = 100
    _attr_native_step = 5
    _attr_native_unit_of_measurement = PERCENTAGE
    _attr_mode = NumberMode.SLIDER

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_screen_brightness"
        self._attr_device_info = coordinator.device_info

    @property
    def native_value(self) -> float | None:
        val = self.coordinator.data.get("screen", {}).get("brightness_percent")
        return float(val) if val is not None else None

    async def async_set_native_value(self, value: float) -> None:
        try:
            await self.coordinator.client.async_post(
                "/api/clockhub/screen/brightness",
                params={"value": max(1, min(100, int(round(value))))},
            )
        except ClockHubError as err:
            raise HomeAssistantError(str(err)) from err
        await self.coordinator.async_request_refresh()
