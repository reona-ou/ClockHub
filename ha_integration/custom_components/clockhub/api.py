"""HTTP client for ClockHub's local ControlServer."""

from __future__ import annotations

from typing import Any

import aiohttp


class ClockHubError(Exception):
    """Base error for ClockHub API failures."""


class ClockHubAuthError(ClockHubError):
    """Raised when X-ClockHub-Token is rejected."""


class ClockHubClient:
    """Async client for ClockHub's local HTTP control server."""

    def __init__(
        self,
        session: aiohttp.ClientSession,
        host: str,
        port: int,
        token: str,
    ) -> None:
        self._session = session
        self.base_url = f"http://{host.strip()}:{port}"
        self._headers = {"X-ClockHub-Token": token}

    async def async_ping(self) -> dict[str, Any]:
        return await self._request("GET", "/api/clockhub/ping")

    async def async_status(self) -> dict[str, Any]:
        return await self._request("GET", "/api/clockhub/status")

    async def async_post(
        self,
        path: str,
        params: dict[str, Any] | None = None,
        json_body: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        return await self._request("POST", path, params=params, json_body=json_body)

    async def async_ble_advertise(self, payload: dict[str, Any]) -> dict[str, Any]:
        return await self._request("POST", "/api/clockhub/ble/advertise", json_body=payload)

    async def async_get_bytes(self, path: str) -> tuple[bytes, str] | None:
        """Fetch raw binary content (e.g. album artwork); returns None on 404."""
        url = f"{self.base_url}{path}"
        timeout = aiohttp.ClientTimeout(total=6)
        try:
            async with self._session.get(
                url,
                headers=self._headers,
                timeout=timeout,
            ) as resp:
                if resp.status == 404:
                    return None
                if resp.status == 401:
                    raise ClockHubAuthError("Invalid ClockHub token")
                if resp.status >= 400:
                    raise ClockHubError(f"HTTP {resp.status}")
                data = await resp.read()
                content_type = resp.headers.get("Content-Type", "image/jpeg").split(";")[0].strip()
                return data, content_type
        except aiohttp.ClientError as err:
            raise ClockHubError(f"Connection failed: {err}") from err

    async def _request(
        self,
        method: str,
        path: str,
        params: dict[str, Any] | None = None,
        json_body: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        url = f"{self.base_url}{path}"
        timeout = aiohttp.ClientTimeout(total=6)
        try:
            async with self._session.request(
                method,
                url,
                headers=self._headers,
                params=params,
                json=json_body,
                timeout=timeout,
            ) as resp:
                data = await resp.json(content_type=None)
                if resp.status == 401:
                    raise ClockHubAuthError("Invalid ClockHub token")
                if resp.status >= 400:
                    err = data.get("error") if isinstance(data, dict) else f"HTTP {resp.status}"
                    raise ClockHubError(str(err))
                if not isinstance(data, dict):
                    raise ClockHubError("Unexpected response format")
                return data
        except aiohttp.ClientError as err:
            raise ClockHubError(f"Connection failed: {err}") from err
