"""Text platform for ClockHub custom BLE advertising parameters."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass

from homeassistant.components.text import TextEntity, TextEntityDescription
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.restore_state import RestoreEntity
from homeassistant.helpers.update_coordinator import CoordinatorEntity

from .const import DOMAIN
from .coordinator import BleDraft, ClockHubCoordinator


@dataclass(frozen=True, kw_only=True)
class ClockHubBleTextDescription(TextEntityDescription):
    """Describes a BLE draft text field."""

    get_fn: Callable[[BleDraft], str]
    set_fn: Callable[[BleDraft, str], None]


BLE_TEXT_FIELDS: tuple[ClockHubBleTextDescription, ...] = (
    ClockHubBleTextDescription(
        key="ble_target_mac",
        name="BLE 模板 MAC",
        icon="mdi:bluetooth-connect",
        native_max=32,
        get_fn=lambda d: d.target_mac,
        set_fn=lambda d, v: setattr(d, "target_mac", v.strip()),
    ),
    ClockHubBleTextDescription(
        key="ble_service_uuids",
        name="BLE Service UUID",
        icon="mdi:identifier",
        native_max=200,
        get_fn=lambda d: d.service_uuids,
        set_fn=lambda d, v: setattr(d, "service_uuids", v.strip()),
    ),
    ClockHubBleTextDescription(
        key="ble_manufacturer_id",
        name="BLE 厂商 ID",
        icon="mdi:factory",
        native_max=16,
        get_fn=lambda d: d.manufacturer_id,
        set_fn=lambda d, v: setattr(d, "manufacturer_id", v.strip()),
    ),
    ClockHubBleTextDescription(
        key="ble_payload_hex",
        name="BLE 自定义载荷 (Hex)",
        icon="mdi:code-braces",
        native_max=200,
        get_fn=lambda d: d.payload_hex,
        set_fn=lambda d, v: setattr(d, "payload_hex", v.strip()),
    ),
)


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    coordinator: ClockHubCoordinator = hass.data[DOMAIN][entry.entry_id]
    async_add_entities(ClockHubBleText(coordinator, desc) for desc in BLE_TEXT_FIELDS)


class ClockHubBleText(CoordinatorEntity[ClockHubCoordinator], RestoreEntity, TextEntity):
    """Editable text parameter for ClockHub BLE advertising."""

    entity_description: ClockHubBleTextDescription
    _attr_has_entity_name = True

    def __init__(
        self,
        coordinator: ClockHubCoordinator,
        description: ClockHubBleTextDescription,
    ) -> None:
        super().__init__(coordinator)
        self.entity_description = description
        self._attr_unique_id = f"{coordinator.entry.entry_id}_{description.key}"
        self._attr_device_info = coordinator.device_info

    async def async_added_to_hass(self) -> None:
        await super().async_added_to_hass()
        if (last := await self.async_get_last_state()) is not None:
            if last.state not in ("unknown", "unavailable"):
                self.entity_description.set_fn(self.coordinator.ble_draft, last.state)

    @property
    def native_value(self) -> str:
        return self.entity_description.get_fn(self.coordinator.ble_draft)

    async def async_set_value(self, value: str) -> None:
        self.entity_description.set_fn(self.coordinator.ble_draft, value)
        self.async_write_ha_state()
