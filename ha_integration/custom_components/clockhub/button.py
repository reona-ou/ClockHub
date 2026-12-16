"""Button platform for ClockHub."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

from homeassistant.components.button import ButtonEntity, ButtonEntityDescription
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.update_coordinator import CoordinatorEntity

from .api import ClockHubError
from .const import DOMAIN
from .coordinator import ClockHubCoordinator


@dataclass(frozen=True, kw_only=True)
class ClockHubActionButtonDescription(ButtonEntityDescription):
    """Describes a simple POST action button."""

    path: str


ACTION_BUTTONS: tuple[ClockHubActionButtonDescription, ...] = (
    ClockHubActionButtonDescription(
        key="media_playpause",
        name="媒体播放/暂停",
        icon="mdi:play-pause",
        path="/api/clockhub/media/playpause",
    ),
    ClockHubActionButtonDescription(
        key="media_next",
        name="下一曲",
        icon="mdi:skip-next",
        path="/api/clockhub/media/next",
    ),
    ClockHubActionButtonDescription(
        key="media_previous",
        name="上一曲",
        icon="mdi:skip-previous",
        path="/api/clockhub/media/previous",
    ),
    ClockHubActionButtonDescription(
        key="volume_up",
        name="音量 +",
        icon="mdi:volume-plus",
        path="/api/clockhub/volume?step=1",
    ),
    ClockHubActionButtonDescription(
        key="volume_down",
        name="音量 -",
        icon="mdi:volume-minus",
        path="/api/clockhub/volume?step=-1",
    ),
)


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    coordinator: ClockHubCoordinator = hass.data[DOMAIN][entry.entry_id]
    entities: list[ButtonEntity] = [
        ClockHubActionButton(coordinator, desc) for desc in ACTION_BUTTONS
    ]
    entities.append(ClockHubBleSendButton(coordinator))
    async_add_entities(entities)


class ClockHubActionButton(CoordinatorEntity[ClockHubCoordinator], ButtonEntity):
    """Simple POST button on the ClockHub device."""

    entity_description: ClockHubActionButtonDescription
    _attr_has_entity_name = True

    def __init__(
        self,
        coordinator: ClockHubCoordinator,
        description: ClockHubActionButtonDescription,
    ) -> None:
        super().__init__(coordinator)
        self.entity_description = description
        self._attr_unique_id = f"{coordinator.entry.entry_id}_{description.key}"
        self._attr_device_info = coordinator.device_info

    async def async_press(self) -> None:
        try:
            await self.coordinator.client.async_post(self.entity_description.path)
        except ClockHubError as err:
            raise HomeAssistantError(str(err)) from err
        await self.coordinator.async_request_refresh()


class ClockHubBleSendButton(CoordinatorEntity[ClockHubCoordinator], ButtonEntity):
    """Triggers BLE advertising using the device's BLE draft entities."""

    _attr_has_entity_name = True
    _attr_name = "发送 BLE 广播"
    _attr_icon = "mdi:bluetooth-audio"

    def __init__(self, coordinator: ClockHubCoordinator) -> None:
        super().__init__(coordinator)
        self._attr_unique_id = f"{coordinator.entry.entry_id}_ble_send"
        self._attr_device_info = coordinator.device_info

    async def async_press(self) -> None:
        draft = self.coordinator.ble_draft
        try:
            payload: dict[str, Any] = {
                "duration_ms": draft.duration_ms,
                "connectable": True,
                "mode": draft.mode,
            }
            if draft.target_mac:
                payload["mac"] = draft.target_mac
            if draft.service_uuids:
                payload["service_uuids"] = [
                    u.strip() for u in draft.service_uuids.split(",") if u.strip()
                ]
            if draft.manufacturer_id and draft.payload_hex:
                payload["manufacturer_data"] = [
                    {"id": int(draft.manufacturer_id), "hex": draft.payload_hex}
                ]
            elif draft.payload_hex and draft.service_uuids:
                first_uuid = draft.service_uuids.split(",")[0].strip()
                payload["service_data"] = [{"uuid": first_uuid, "hex": draft.payload_hex}]
            await self.coordinator.client.async_ble_advertise(payload)
        except ValueError as err:
            raise HomeAssistantError(f"BLE 参数格式错误: {err}") from err
        except ClockHubError as err:
            raise HomeAssistantError(str(err)) from err
