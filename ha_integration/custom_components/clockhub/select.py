"""Select platform for ClockHub BLE advertising mode."""

from __future__ import annotations

from homeassistant.components.select import SelectEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.restore_state import RestoreEntity
from homeassistant.helpers.update_coordinator import CoordinatorEntity

from .const import BLE_MODES, DOMAIN
from .coordinator import ClockHubCoordinator


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    coordinator: ClockHubCoordinator = hass.data[DOMAIN][entry.entry_id]
    async_add_entities([ClockHubBleModeSelect(coordinator)])


class ClockHubBleModeSelect(CoordinatorEntity[ClockHubCoordinator], RestoreEntity, SelectEntity):
    """Selects the BLE advertising mode (low_power, balanced, low_latency)."""

    _attr_has_entity_name = True
    _attr_name = "BLE 广播模式"
    _attr_icon = "mdi:bluetooth-settings"
    _attr_options = BLE_MODES

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_ble_mode"
        self._attr_device_info = coordinator.device_info

    async def async_added_to_hass(self) -> None:
        await super().async_added_to_hass()
        if (last := await self.async_get_last_state()) is not None:
            if last.state in BLE_MODES:
                self.coordinator.ble_draft.mode = last.state

    @property
    def current_option(self) -> str:
        return self.coordinator.ble_draft.mode

    async def async_select_option(self, option: str) -> None:
        if option in BLE_MODES:
            self.coordinator.ble_draft.mode = option
            self.async_write_ha_state()
