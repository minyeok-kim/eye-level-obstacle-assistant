"""Receive live DecisionEngine results over TCP and forward them to the ESP32."""

import argparse
import asyncio
from contextlib import suppress
import json
import logging
import time

DEFAULT_PORT = 8765
MAX_LINE_BYTES = 4096
log = logging.getLogger(__name__)


def now_ms():
    return time.time_ns() // 1_000_000


class DecisionPublisher:
    """Keep one TCP connection from the inference server to the BLE laptop."""

    def __init__(self, host, port=DEFAULT_PORT):
        self.host = host
        self.port = port
        self.reader = None
        self.writer = None

    async def publish(self, result):
        command = result["command"]
        packet = {
            "sent_at_ms": now_ms(),
            "command": {key: command.get(key) for key in ("direction", "motor_direction", "level", "valid_for_ms")},
        }
        try:
            if self.writer is None or self.reader.at_eof():
                await self.close()
                self.reader, self.writer = await asyncio.wait_for(
                    asyncio.open_connection(self.host, self.port), timeout=0.5
                )
            self.writer.write(json.dumps(packet).encode("utf-8") + b"\n")
            await asyncio.wait_for(self.writer.drain(), timeout=0.5)
        except (OSError, TimeoutError):
            await self.close()
            raise

    async def close(self):
        if self.writer is None:
            return
        writer = self.writer
        self.writer = None
        self.reader = None
        writer.close()
        with suppress(OSError):
            await writer.wait_closed()


class LiveBridge:
    def __init__(self):
        self.receiving = False

    async def handle(self, reader, writer):
        from bleak.exc import BleakError

        from .ble_sender import connect_haptics

        try:
            if self.receiving:
                log.warning("Another decision publisher is already connected.")
                return
            self.receiving = True
            try:
                async with connect_haptics() as sender:
                    log.info("ESP32 connected. Forwarding live decisions.")
                    while line := await reader.readline():
                        packet = json.loads(line)
                        sent_at_ms = packet["sent_at_ms"]
                        if type(sent_at_ms) is not int:
                            raise ValueError("sent_at_ms must be an integer")
                        await sender.send_decision(
                            packet["command"], elapsed_ms=now_ms() - sent_at_ms
                        )
            finally:
                self.receiving = False
        except (BleakError, OSError, RuntimeError, ValueError, KeyError, TypeError) as error:
            log.warning("Live session closed: %s", error)
        finally:
            writer.close()
            with suppress(OSError):
                await writer.wait_closed()


async def serve(host, port):
    bridge = LiveBridge()
    server = await asyncio.start_server(bridge.handle, host, port, limit=MAX_LINE_BYTES)
    async with server:
        log.info("Waiting for live decisions on %s:%s", host, port)
        await server.serve_forever()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1", help="IP address to listen on")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    try:
        asyncio.run(serve(args.host, args.port))
    except KeyboardInterrupt:
        pass
    except OSError as error:
        parser.exit(1, f"Could not start the live bridge: {error}\n")


if __name__ == "__main__":
    main()
