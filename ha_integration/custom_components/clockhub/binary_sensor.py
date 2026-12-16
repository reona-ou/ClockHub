"""Binary sensor platform for ClockHub."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

from homeassistant.components.binary_sensor import (
    BinarySensorDeviceClass,
    BinarySensorEntity,
    BinarySensorEntityDescription,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.update_coordinator import CoordinatorEntity

from .const import DOMAIN
from .coordinator import ClockHubCoordinator


@dataclass(frozen=True, kw_only=True)
class ClockHubBinarySensorDescription(BinarySensorEntityDescription):
    """Describes a ClockHub binary sensor."""

    value_fn: Callable[[dict[str, Any]], bool | None]


BINARY_SENSORS: tuple[ClockHubBinarySensorDescription, ...] = (
    ClockHubBinarySensorDescription(
        key="indoor_online",
        name="温湿度计在线",
        device_class=BinarySensorDeviceClass.CONNECTIVITY,
        value_fn=lambda d: d.get("sensor", {}).get("online"),
    ),
    ClockHubBinarySensorDescription(
        key="media_playing",
        name="媒体播放中",
        icon="mdi:play-circle-outline",
        value_fn=lambda d: d.get("media", {}).get("playing"),
    ),
    ClockHubBinarySensorDescription(
        key="audio_released",
        name="蓝牙音频已释放",
        icon="mdi:bluetooth-off",
        value_fn=lambda d: d.get("bluetooth", {}).get("audio_released"),
    ),
    ClockHubBinarySensorDescription(
        key="phone_charging",
        name="手机外接供电",
        device_class=BinarySensorDeviceClass.PLUG,
        value_fn=lambda d: d.get("phone_battery", {}).get("charging"),
    ),
)


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    coordinator: ClockHubCoordinator = hass.data[DOMAIN][entry.entry_id]
    async_add_entities(ClockHubBinarySensor(coordinator, desc) for desc in BINARY_SENSORS)


class ClockHubBinarySensor(CoordinatorEntity[ClockHubCoordinator], BinarySensorEntity):
    """Representation of a ClockHub binary sensor."""

    entity_description: ClockHubBinarySensorDescription
    _attr_has_entity_name = True

    def __init__(
        self,
        coordinator: ClockHubCoordinator,
        description: ClockHubBinarySensorDescription,
    ) -> None:
        super().__init__(coordinator)
        self.entity_description = description
        self._attr_unique_id = f"{coordinator.entry.entry_id}_{description.key}"
        self._attr_device_info = coordinator.device_info

    @property
    def is_on(self) -> bool | None:
        return self.entity_description.value_fn(self.coordinator.data or {})
