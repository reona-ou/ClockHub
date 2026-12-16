"""DataUpdateCoordinator and shared BLE draft state for ClockHub."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import timedelta
import logging
from typing import Any

from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.update_coordinator import DataUpdateCoordinator, UpdateFailed

from .api import ClockHubClient, ClockHubError
from .const import BLE_MODE_BALANCED, DEFAULT_SCAN_INTERVAL, DOMAIN

_LOGGER = logging.getLogger(__name__)


@dataclass
class BleDraft:
    """Mutable BLE advertising parameters edited via device entities."""

    mode: str = BLE_MODE_BALANCED
    target_mac: str = ""
    service_uuids: str = ""
    manufacturer_id: str = ""
    payload_hex: str = ""
    duration_ms: int = 8000


class ClockHubCoordinator(DataUpdateCoordinator[dict[str, Any]]):
    """Polls ClockHub status and holds the device's BLE advertising draft."""

    def __init__(
        self,
        hass: HomeAssistant,
        entry: ConfigEntry,
        client: ClockHubClient,
        device_name: str,
        scan_interval: int = DEFAULT_SCAN_INTERVAL,
    ) -> None:
        super().__init__(
            hass,
            _LOGGER,
            name=f"{DOMAIN}_{entry.entry_id}",
            update_interval=timedelta(seconds=max(2, scan_interval)),
        )
        self.entry = entry
        self.client = client
        self.device_name = device_name
        self.ble_draft = BleDraft()

    @property
    def device_info(self) -> DeviceInfo:
        return DeviceInfo(
            identifiers={(DOMAIN, self.entry.entry_id)},
            name=self.device_name,
            manufacturer="ClockHub",
            model="Desk Clock & BLE Hub",
            configuration_url=self.client.base_url,
        )

    async def _async_update_data(self) -> dict[str, Any]:
        try:
            return await self.client.async_status()
        except ClockHubError as err:
            raise UpdateFailed(str(err)) from err
