"""Constants for the ClockHub integration."""

from homeassistant.const import Platform

DOMAIN = "clockhub"

CONF_HOST = "host"
CONF_PORT = "port"
CONF_TOKEN = "token"
CONF_NAME = "name"
CONF_SCAN_INTERVAL = "scan_interval"

DEFAULT_NAME = "ClockHub"
DEFAULT_PORT = 8765
DEFAULT_SCAN_INTERVAL = 5

PLATFORMS: list[Platform] = [
    Platform.SENSOR,
    Platform.BINARY_SENSOR,
    Platform.BUTTON,
    Platform.SWITCH,
    Platform.NUMBER,
    Platform.SELECT,
    Platform.TEXT,
    Platform.MEDIA_PLAYER,
]

BLE_MODE_LOW_POWER = "low_power"
BLE_MODE_BALANCED = "balanced"
BLE_MODE_LOW_LATENCY = "low_latency"
BLE_MODES = [BLE_MODE_LOW_POWER, BLE_MODE_BALANCED, BLE_MODE_LOW_LATENCY]

SERVICE_BLE_ADVERTISE = "ble_advertise"
SERVICE_NOTIFY = "notify"
