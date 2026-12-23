"""Send haptic commands to the Capstone-Haptic ESP32 over BLE."""

import argparse
import asyncio
from contextlib import asynccontextmanager
from itertools import count
import logging
from math import ceil, isfinite

from bleak import BleakClient, BleakScanner
from bleak.exc import BleakError


DEVICE_NAME = "Capstone-Haptic"
SERVICE = "6eaca701-a2cb-4d00-bb47-57b827ab6900"
COMMAND = "6eaca702-a2cb-4d00-bb47-57b827ab6900"
STATUS = "6eaca703-a2cb-4d00-bb47-57b827ab6900"
MAX_VALID_MS = 750
REFRESH_SECONDS = 0.10
DECISION_ACTIONS = {
    ("left", "preview"): "LP",
    ("left", "normal"): "LN",
    ("left", "urgent"): "LU",
    ("center", "preview"): "CP",
    ("center", "normal"): "CN",
    ("center", "urgent"): "CU",
    ("right", "preview"): "RP",
    ("right", "normal"): "RN",
    ("right", "urgent"): "RU",
}
ACTIONS = (*DECISION_ACTIONS.values(), "LS", "CS", "RS", "OFF")


def decision_alert(command):
    """Translate the command dictionary from DecisionEngine into a BLE action."""
    level = command["level"]
    if level == "off":
        return "OFF", 0
    if level == "stop":
        action = {"left": "LS", "right": "RS"}.get(command.get("motor_direction"), "CS")
    else:
        direction = command.get("direction")
        action = DECISION_ACTIONS.get((direction, level))
        if action is None:
            raise ValueError(f"Unknown direction or level: {direction!r}, {level!r}")
    valid_ms = command["valid_for_ms"]
    if type(valid_ms) is not int:
        raise ValueError("valid_for_ms must be an integer")
    valid_ms = min(MAX_VALID_MS, valid_ms)
    return (action, valid_ms) if valid_ms > 0 else ("OFF", 0)


class HapticSender:
    def __init__(self, client):
        self.client = client
        self.sequence = count(1)

    async def check_ready(self):
        value = await asyncio.wait_for(self.client.read_gatt_char(STATUS), timeout=2)
        status = bytes(value).decode("ascii")
        if status != "READY":
            raise RuntimeError(f"ESP32 status: {status}. Check the mux and all six channels.")

    async def send(self, action, valid_ms=MAX_VALID_MS):
        if action not in ACTIONS:
            raise ValueError(f"Unknown BLE action: {action!r}")
        if action != "OFF" and (type(valid_ms) is not int or not 1 <= valid_ms <= MAX_VALID_MS):
            raise ValueError(f"valid_ms must be between 1 and {MAX_VALID_MS}")
        message = f"{action} {next(self.sequence)}"
        if action != "OFF":
            message += f" {valid_ms}"
        await asyncio.wait_for(
            self.client.write_gatt_char(COMMAND, message.encode("ascii"), response=True),
            timeout=0.5,
        )

    async def send_decision(self, command, *, elapsed_ms=0):
        action, valid_ms = decision_alert(command)
        remaining_ms = valid_ms - max(0, elapsed_ms)
        if remaining_ms > 0:
            await self.send(action, remaining_ms)
        else:
            await self.send("OFF")


@asynccontextmanager
async def connect_haptics():
    device = await BleakScanner.find_device_by_name(
        DEVICE_NAME, timeout=10, service_uuids=[SERVICE]
    )
    if device is None:
        raise RuntimeError("Capstone-Haptic not found. Check ESP32 power and Bluetooth.")
    async with BleakClient(device, timeout=10) as client:
        sender = HapticSender(client)
        await sender.check_ready()
        try:
            yield sender
        finally:
            if client.is_connected:
                try:
                    await sender.send("OFF")
                except (BleakError, TimeoutError) as error:
                    logging.warning("Final OFF could not be sent: %s", error)


async def test_pattern(action, seconds):
    async with connect_haptics() as sender:
        print(f"{DEVICE_NAME} READY. Testing {action}.")
        if action == "OFF":
            return
        clock = asyncio.get_running_loop().time
        deadline = clock() + seconds
        remaining = deadline - clock()
        while remaining > 0:
            await sender.send(action, min(MAX_VALID_MS, ceil(remaining * 1000)))
            await asyncio.sleep(min(REFRESH_SECONDS, remaining))
            remaining = deadline - clock()
        await sender.check_ready()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", type=str.upper, choices=ACTIONS)
    parser.add_argument("--seconds", type=float, default=2.0)
    args = parser.parse_args()
    if not isfinite(args.seconds) or args.seconds <= 0:
        parser.error("--seconds must be a positive finite number.")
    try:
        asyncio.run(test_pattern(args.action, args.seconds))
    except (BleakError, OSError, RuntimeError, TimeoutError) as error:
        parser.exit(1, f"BLE test failed: {error}\n")


if __name__ == "__main__":
    main()
