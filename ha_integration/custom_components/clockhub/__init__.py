"""ClockHub Home Assistant integration."""

from __future__ import annotations

from typing import Any

import voluptuous as vol

from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, ServiceCall
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers.aiohttp_client import async_get_clientsession

from .api import ClockHubClient, ClockHubError
from .const import (
    CONF_HOST,
    CONF_NAME,
    CONF_PORT,
    CONF_SCAN_INTERVAL,
    CONF_TOKEN,
    DEFAULT_NAME,
    DEFAULT_PORT,
    DEFAULT_SCAN_INTERVAL,
    DOMAIN,
    PLATFORMS,
    SERVICE_BLE_ADVERTISE,
    SERVICE_NOTIFY,
)
from .coordinator import ClockHubCoordinator

SERVICE_BLE_ADVERTISE_SCHEMA = vol.Schema(
    {
        vol.Optional("entry_id"): cv.string,
        vol.Optional("mac"): cv.string,
        vol.Optional("service_uuids"): vol.Any(cv.string, [cv.string]),
        vol.Optional("service_data_uuid"): cv.string,
        vol.Optional("service_data_hex"): cv.string,
        vol.Optional("manufacturer_id"): vol.All(vol.Coerce(int), vol.Range(min=0, max=65535)),
        vol.Optional("manufacturer_data_hex"): cv.string,
        vol.Optional("duration_ms", default=8000): vol.All(
            vol.Coerce(int), vol.Range(min=1000, max=15000)
        ),
        vol.Optional("connectable", default=True): cv.boolean,
        vol.Optional("include_name", default=False): cv.boolean,
        vol.Optional("include_tx_power", default=False): cv.boolean,
        vol.Optional("mode", default="balanced"): vol.In(["low_power", "balanced", "low_latency"]),
    }
)

SERVICE_NOTIFY_SCHEMA = vol.Schema(
    {
        vol.Optional("entry_id"): cv.string,
        vol.Optional("title", default=""): cv.string,
        vol.Required("message"): cv.string,
        vol.Optional("duration_ms", default=8000): vol.All(
            vol.Coerce(int), vol.Range(min=1000, max=30000)
        ),
    }
)


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    """Set up ClockHub from a config entry."""
    cfg = {**entry.data, **entry.options}
    session = async_get_clientsession(hass)
    client = ClockHubClient(
        session=session,
        host=cfg[CONF_HOST],
        port=int(cfg.get(CONF_PORT, DEFAULT_PORT)),
        token=cfg[CONF_TOKEN],
    )
    coordinator = ClockHubCoordinator(
        hass=hass,
        entry=entry,
        client=client,
        device_name=cfg.get(CONF_NAME, DEFAULT_NAME),
        scan_interval=int(cfg.get(CONF_SCAN_INTERVAL, DEFAULT_SCAN_INTERVAL)),
    )
    await coordinator.async_config_entry_first_refresh()

    hass.data.setdefault(DOMAIN, {})[entry.entry_id] = coordinator
    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    entry.async_on_unload(entry.add_update_listener(_async_update_listener))

    if not hass.services.has_service(DOMAIN, SERVICE_BLE_ADVERTISE):
        async def _handle_ble_advertise(call: ServiceCall) -> None:
            entries: dict[str, ClockHubCoordinator] = hass.data.get(DOMAIN, {})
            if not entries:
                raise HomeAssistantError("No ClockHub instance configured")
            entry_id = call.data.get("entry_id")
            if entry_id:
                target = entries.get(entry_id)
                if target is None:
                    raise HomeAssistantError(f"Unknown ClockHub entry_id: {entry_id}")
            else:
                target = next(iter(entries.values()))

            try:
                payload = _build_ble_payload(call.data)
                await target.client.async_ble_advertise(payload)
            except ClockHubError as err:
                raise HomeAssistantError(str(err)) from err

        hass.services.async_register(
            DOMAIN,
            SERVICE_BLE_ADVERTISE,
            _handle_ble_advertise,
            schema=SERVICE_BLE_ADVERTISE_SCHEMA,
        )

    if not hass.services.has_service(DOMAIN, SERVICE_NOTIFY):
        async def _handle_notify(call: ServiceCall) -> None:
            entries: dict[str, ClockHubCoordinator] = hass.data.get(DOMAIN, {})
            if not entries:
                raise HomeAssistantError("No ClockHub instance configured")
            entry_id = call.data.get("entry_id")
            if entry_id:
                target = entries.get(entry_id)
                if target is None:
                    raise HomeAssistantError(f"Unknown ClockHub entry_id: {entry_id}")
            else:
                target = next(iter(entries.values()))

            payload = {
                "title": (call.data.get("title") or "").strip(),
                "message": (call.data.get("message") or "").strip(),
                "duration_ms": int(call.data.get("duration_ms", 8000)),
            }
            try:
                await target.client.async_post("/api/clockhub/screen/notify", json_body=payload)
            except ClockHubError as err:
                raise HomeAssistantError(str(err)) from err

        hass.services.async_register(
            DOMAIN,
            SERVICE_NOTIFY,
            _handle_notify,
            schema=SERVICE_NOTIFY_SCHEMA,
        )

    return True


def _build_ble_payload(data: dict[str, Any]) -> dict[str, Any]:
    payload: dict[str, Any] = {
        "duration_ms": int(data.get("duration_ms", 8000)),
        "connectable": bool(data.get("connectable", True)),
        "include_name": bool(data.get("include_name", False)),
        "include_tx_power": bool(data.get("include_tx_power", False)),
        "mode": data.get("mode", "balanced"),
    }
    mac = (data.get("mac") or "").strip()
    if mac:
        payload["mac"] = mac

    raw_uuids = data.get("service_uuids")
    if isinstance(raw_uuids, str) and raw_uuids.strip():
        payload["service_uuids"] = [u.strip() for u in raw_uuids.split(",") if u.strip()]
    elif isinstance(raw_uuids, list) and raw_uuids:
        payload["service_uuids"] = [str(u).strip() for u in raw_uuids if str(u).strip()]

    sd_uuid = (data.get("service_data_uuid") or "").strip()
    sd_hex = (data.get("service_data_hex") or "").strip()
    if sd_uuid and sd_hex:
        payload["service_data"] = [{"uuid": sd_uuid, "hex": sd_hex}]

    mfg_id = data.get("manufacturer_id")
    mfg_hex = (data.get("manufacturer_data_hex") or "").strip()
    if mfg_id is not None and mfg_hex:
        payload["manufacturer_data"] = [{"id": int(mfg_id), "hex": mfg_hex}]

    return payload


async def _async_update_listener(hass: HomeAssistant, entry: ConfigEntry) -> None:
    await hass.config_entries.async_reload(entry.entry_id)


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    """Unload a config entry."""
    unload_ok = await hass.config_entries.async_unload_platforms(entry, PLATFORMS)
    if unload_ok:
        domain_data: dict[str, Any] = hass.data.get(DOMAIN, {})
        domain_data.pop(entry.entry_id, None)
        if not domain_data and hass.services.has_service(DOMAIN, SERVICE_BLE_ADVERTISE):
            hass.services.async_remove(DOMAIN, SERVICE_BLE_ADVERTISE)
        if not domain_data and hass.services.has_service(DOMAIN, SERVICE_NOTIFY):
            hass.services.async_remove(DOMAIN, SERVICE_NOTIFY)
    return unload_ok
