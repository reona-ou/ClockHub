"""Sensor platform for ClockHub."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

from homeassistant.components.sensor import (
    SensorDeviceClass,
    SensorEntity,
    SensorEntityDescription,
    SensorStateClass,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import (
    LIGHT_LUX,
    PERCENTAGE,
    SIGNAL_STRENGTH_DECIBELS_MILLIWATT,
    UnitOfTemperature,
)
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.update_coordinator import CoordinatorEntity

from .const import DOMAIN
from .coordinator import ClockHubCoordinator


@dataclass(frozen=True, kw_only=True)
class ClockHubSensorDescription(SensorEntityDescription):
    """Describes a ClockHub sensor."""

    value_fn: Callable[[dict[str, Any]], Any]
    attrs_fn: Callable[[dict[str, Any]], dict[str, Any]] | None = None


SENSORS: tuple[ClockHubSensorDescription, ...] = (
    ClockHubSensorDescription(
        key="indoor_temperature",
        translation_key="indoor_temperature",
        name="室内温度",
        native_unit_of_measurement=UnitOfTemperature.CELSIUS,
        device_class=SensorDeviceClass.TEMPERATURE,
        state_class=SensorStateClass.MEASUREMENT,
        suggested_display_precision=2,
        value_fn=lambda d: d.get("sensor", {}).get("temperature"),
    ),
    ClockHubSensorDescription(
        key="indoor_humidity",
        translation_key="indoor_humidity",
        name="室内湿度",
        native_unit_of_measurement=PERCENTAGE,
        device_class=SensorDeviceClass.HUMIDITY,
        state_class=SensorStateClass.MEASUREMENT,
        suggested_display_precision=1,
        value_fn=lambda d: d.get("sensor", {}).get("humidity"),
    ),
    ClockHubSensorDescription(
        key="indoor_battery",
        translation_key="indoor_battery",
        name="温湿度计电量",
        native_unit_of_measurement=PERCENTAGE,
        device_class=SensorDeviceClass.BATTERY,
        state_class=SensorStateClass.MEASUREMENT,
        value_fn=lambda d: d.get("sensor", {}).get("battery"),
    ),
    ClockHubSensorDescription(
        key="indoor_rssi",
        translation_key="indoor_rssi",
        name="温湿度计信号",
        native_unit_of_measurement=SIGNAL_STRENGTH_DECIBELS_MILLIWATT,
        device_class=SensorDeviceClass.SIGNAL_STRENGTH,
        state_class=SensorStateClass.MEASUREMENT,
        value_fn=lambda d: d.get("sensor", {}).get("rssi"),
    ),
    ClockHubSensorDescription(
        key="illuminance",
        translation_key="illuminance",
        name="环境光照",
        native_unit_of_measurement=LIGHT_LUX,
        device_class=SensorDeviceClass.ILLUMINANCE,
        state_class=SensorStateClass.MEASUREMENT,
        value_fn=lambda d: d.get("light", {}).get("lux"),
    ),
    ClockHubSensorDescription(
        key="media_state",
        translation_key="media_state",
        name="媒体状态",
        icon="mdi:music",
        value_fn=lambda d: (
            "playing"
            if d.get("media", {}).get("playing")
            else ("paused" if d.get("media", {}).get("available") else "idle")
        ),
        attrs_fn=lambda d: {
            "title": d.get("media", {}).get("title"),
            "artist": d.get("media", {}).get("artist"),
            "app": d.get("media", {}).get("app"),
        },
    ),
    ClockHubSensorDescription(
        key="media_volume",
        translation_key="media_volume",
        name="媒体音量",
        icon="mdi:volume-high",
        native_unit_of_measurement=PERCENTAGE,
        state_class=SensorStateClass.MEASUREMENT,
        value_fn=lambda d: d.get("audio", {}).get("percent"),
    ),
    ClockHubSensorDescription(
        key="phone_battery",
        translation_key="phone_battery",
        name="手机电量",
        device_class=SensorDeviceClass.BATTERY,
        state_class=SensorStateClass.MEASUREMENT,
        native_unit_of_measurement=PERCENTAGE,
        value_fn=lambda d: d.get("phone_battery", {}).get("percent"),
        attrs_fn=lambda d: {
            "charging": d.get("phone_battery", {}).get("charging"),
            "plugged": d.get("phone_battery", {}).get("plugged"),
        },
    ),
    ClockHubSensorDescription(
        key="phone_battery_temperature",
        translation_key="phone_battery_temperature",
        name="手机电池温度",
        device_class=SensorDeviceClass.TEMPERATURE,
        state_class=SensorStateClass.MEASUREMENT,
        native_unit_of_measurement=UnitOfTemperature.CELSIUS,
        suggested_display_precision=1,
        value_fn=lambda d: d.get("phone_battery", {}).get("temperature"),
    ),
)


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    coordinator: ClockHubCoordinator = hass.data[DOMAIN][entry.entry_id]
    async_add_entities(ClockHubSensor(coordinator, desc) for desc in SENSORS)


class ClockHubSensor(CoordinatorEntity[ClockHubCoordinator], SensorEntity):
    """Representation of a ClockHub sensor."""

    entity_description: ClockHubSensorDescription
    _attr_has_entity_name = True

    def __init__(
        self,
        coordinator: ClockHubCoordinator,
        description: ClockHubSensorDescription,
    ) -> None:
        super().__init__(coordinator)
        self.entity_description = description
        self._attr_unique_id = f"{coordinator.entry.entry_id}_{description.key}"
        self._attr_device_info = coordinator.device_info

    @property
    def native_value(self) -> Any:
        return self.entity_description.value_fn(self.coordinator.data or {})

    @property
    def extra_state_attributes(self) -> dict[str, Any] | None:
        if self.entity_description.attrs_fn is None:
            return None
        return self.entity_description.attrs_fn(self.coordinator.data or {})
