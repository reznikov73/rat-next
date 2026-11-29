#!/usr/bin/env python3
"""Mock-агент Rat Next для проверки Android-клиента без Windows-машины.

Регистрируется на relay по 6-значному ID и отдаёт тестовый H.264-поток,
повторяя проводной протокол настоящего агента: mux v1, protobuf `rat.v0`
(Hello/Ping/Pong), meta-сообщения (SessionInfo, мониторы, буфер обмена)
и разбор канала ввода.

Пример:
    python tools/mock_agent.py --relay 193.7.203.222:8889 --id 123456 \
        --stream tools/test.h264
"""

import argparse
import math
import socket
import struct
import sys
import threading
import time

MAGIC = 0xAA
CH_CONTROL, CH_INPUT, CH_CURSOR, CH_VIDEO = 0, 1, 2, 3
FLAG_KEYFRAME, FLAG_DROPPABLE = 0x01, 0x02

# Метка времени от старта процесса: по ней видно, с какой частотой доходят
# события ввода (например, разносятся ли пачки VK_BACK от Gboard).
START = time.monotonic()


def stamp() -> str:
    return f"{time.monotonic() - START:7.3f}"


def varint(value: int) -> bytes:
    out = bytearray()
    while True:
        chunk = value & 0x7F
        value >>= 7
        if value:
            out.append(chunk | 0x80)
        else:
            out.append(chunk)
            return bytes(out)


def field_varint(number: int, value: int) -> bytes:
    return varint(number << 3) + varint(value)


def field_bytes(number: int, data: bytes) -> bytes:
    return varint((number << 3) | 2) + varint(len(data)) + data


def read_varint(buf: bytes, pos: int):
    shift = 0
    result = 0
    while True:
        byte = buf[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return result, pos
        shift += 7
        if shift > 63:
            raise ValueError("varint слишком длинный")


def parse_fields(buf: bytes):
    pos = 0
    while pos < len(buf):
        tag, pos = read_varint(buf, pos)
        number, wire = tag >> 3, tag & 7
        if wire == 0:
            value, pos = read_varint(buf, pos)
            yield number, value
        elif wire == 2:
            length, pos = read_varint(buf, pos)
            yield number, buf[pos:pos + length]
            pos += length
        else:
            return


def hello() -> bytes:
    inner = (
        field_bytes(1, b"mock-agent")
        + field_bytes(2, b"video.h264")
        + field_bytes(2, b"mux.v1")
    )
    return field_varint(1, 1) + field_bytes(10, inner)


def pong(request_id: int, nonce: int) -> bytes:
    return (
        field_varint(1, 1)
        + field_varint(2, request_id)
        + field_bytes(12, field_varint(1, nonce))
    )


def session_info(width: int, height: int) -> bytes:
    return bytes([MAGIC, 1]) + struct.pack(
        ">hhHHhhhhH", 0, 0, width, height, 0, 0, width, height, 0
    )


def monitors(items) -> bytes:
    out = bytes([MAGIC, 3, len(items)])
    for index, width, height in items:
        out += struct.pack(">HHH", index, width, height)
    return out


def clip_payload(text: str) -> bytes:
    return bytes([MAGIC, 4]) + text.encode("utf-8")


class Mux:
    def __init__(self):
        self.seq = 0
        self.lock = threading.Lock()

    def frame(self, channel: int, flags: int, payload: bytes) -> bytes:
        with self.lock:
            seq = self.seq
            self.seq = (self.seq + 1) & 0xFFFFFFFF
        return bytes([1, channel, flags]) + struct.pack(">II", seq, len(payload)) + payload


def read_line(sock: socket.socket, limit: int = 256):
    data = bytearray()
    while True:
        chunk = sock.recv(1)
        if not chunk:
            return None
        if chunk == b"\n":
            return data.decode("utf-8", "replace")
        data += chunk
        if len(data) > limit:
            raise ValueError("слишком длинная строка")


def split_access_units(data: bytes):
    """Нарезать Annex-B на access units: новый кадр начинается со слайса (1/5)."""
    starts = []
    index = 0
    while True:
        found = data.find(b"\x00\x00\x01", index)
        if found < 0:
            break
        starts.append(found)
        index = found + 3
    nals = []
    for position, start in enumerate(starts):
        end = starts[position + 1] if position + 1 < len(starts) else len(data)
        nals.append((start, end, data[start + 3] & 0x1F))

    units = []
    pending = []
    current = []
    for start, end, nal_type in nals:
        chunk = data[start:end]
        if nal_type in (1, 5):
            if current:
                units.append(b"".join(current))
            current = pending + [chunk]
            pending = []
        else:
            # SPS/PPS/SEI относятся к следующему кадру, а не к предыдущему.
            if current:
                units.append(b"".join(current))
                current = []
            pending.append(chunk)
    if current:
        units.append(b"".join(current))
    if pending:
        if units:
            units[-1] += b"".join(pending)
        else:
            units.append(b"".join(pending))
    return units


def is_keyframe(unit: bytes) -> bool:
    index = 0
    while True:
        found = unit.find(b"\x00\x00\x01", index)
        if found < 0:
            return False
        if found + 3 < len(unit) and (unit[found + 3] & 0x1F) == 5:
            return True
        index = found + 3


def parse_input(payload: bytes):
    if len(payload) < 2:
        return []
    count = int.from_bytes(payload[:2], "big")
    pos = 2
    events = []
    for _ in range(count):
        if pos >= len(payload):
            break
        tag = payload[pos]
        pos += 1
        if tag == 1:
            x, y = struct.unpack(">HH", payload[pos:pos + 4])
            pos += 4
            events.append(("move", x, y))
        elif tag == 2:
            button = payload[pos]
            down = payload[pos + 1]
            x, y = struct.unpack(">HH", payload[pos + 2:pos + 6])
            pos += 6
            events.append(("button", button, down, x, y))
        elif tag == 3:
            _, dy, x, y = struct.unpack(">hhHH", payload[pos:pos + 8])
            pos += 8
            events.append(("wheel", dy, x, y))
        elif tag == 4:
            vk = int.from_bytes(payload[pos:pos + 2], "big")
            down = payload[pos + 2]
            pos += 3
            events.append(("key", vk, down))
        else:
            events.append(("unknown", tag))
            break
    return events


def read_loop(sock: socket.socket, send, stop: threading.Event, stats: dict):
    buf = b""
    while not stop.is_set():
        try:
            chunk = sock.recv(64 * 1024)
        except OSError:
            break
        if not chunk:
            break
        buf += chunk
        while len(buf) >= 11:
            channel = buf[1]
            flags = buf[2]
            length = int.from_bytes(buf[7:11], "big")
            if len(buf) < 11 + length:
                break
            payload = buf[11:11 + length]
            buf = buf[11 + length:]
            if channel == CH_CONTROL:
                if payload[:1] == bytes([MAGIC]):
                    if payload[1] == 4:
                        print(f"[mock] клиент прислал текст: {payload[2:].decode('utf-8', 'replace')!r}", flush=True)
                    elif payload[1] == 2:
                        print("[mock] клиент просит переключить монитор", flush=True)
                else:
                    fields = dict(parse_fields(payload))
                    if 11 in fields:
                        nonce = 0
                        inner = dict(parse_fields(fields[11]))
                        if 1 in inner:
                            nonce = inner[1]
                        request_id = fields.get(2, 0)
                        send(CH_CONTROL, 0, pong(request_id, nonce))
                        stats["pings"] += 1
            elif channel == CH_INPUT:
                for event in parse_input(payload):
                    if event[0] == "move":
                        stats["moves"] += 1
                        stats["last"] = event[1:]
                    elif event[0] == "key":
                        print(f"[{stamp()}] клавиша vk={event[1]} {'вниз' if event[2] else 'вверх'}", flush=True)
                    elif event[0] == "button":
                        print(f"[{stamp()}] кнопка {event[1]} {'вниз' if event[2] else 'вверх'} @ {event[3]},{event[4]}", flush=True)
                    elif event[0] == "wheel":
                        print(f"[{stamp()}] колесо {event[1]}", flush=True)
    stop.set()
    print("[mock] вьюер отключился", flush=True)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--relay", default="193.7.203.222:8889")
    parser.add_argument("--id", required=True)
    parser.add_argument("--stream", required=True)
    parser.add_argument("--fps", type=float, default=30.0)
    parser.add_argument("--width", type=int, default=1280)
    parser.add_argument("--height", type=int, default=720)
    args = parser.parse_args()

    host, port_text = args.relay.rsplit(":", 1)
    port = int(port_text)

    with open(args.stream, "rb") as handle:
        raw = handle.read()
    frames = split_access_units(raw)
    if not frames:
        print("[mock] в потоке нет кадров", file=sys.stderr)
        return 1
    keyframes = [is_keyframe(frame) for frame in frames]
    print(f"[mock] кадров в потоке: {len(frames)}, ключевых: {sum(keyframes)}", flush=True)

    sock = socket.create_connection((host, port), timeout=15)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    sock.sendall(f"REG {args.id} mock-agent\n".encode("utf-8"))
    line = read_line(sock)
    if not line or not line.startswith("OK"):
        print(f"[mock] relay: {line}", file=sys.stderr)
        return 1
    print(f"[mock] зарегистрирован {args.id}, жду вьюера…", flush=True)
    sock.settimeout(300)
    line = read_line(sock)
    if not line or not line.startswith("PAIRED"):
        print(f"[mock] relay: {line}", file=sys.stderr)
        return 1
    sock.settimeout(None)
    print("[mock] вьюер подключился", flush=True)

    mux = Mux()
    write_lock = threading.Lock()

    def send(channel: int, flags: int, payload: bytes) -> None:
        frame = mux.frame(channel, flags, payload)
        with write_lock:
            sock.sendall(frame)

    send(CH_CONTROL, 0, hello())
    send(CH_CONTROL, 0, session_info(args.width, args.height))
    send(CH_CONTROL, 0, monitors([(0, args.width, args.height)]))

    stop = threading.Event()
    stats = {"moves": 0, "pings": 0, "last": None}
    threading.Thread(target=read_loop, args=(sock, send, stop, stats), daemon=True).start()

    start = time.monotonic()
    next_at = start
    sent = 0
    next_cursor = start
    clip_sent = False
    while not stop.is_set():
        now = time.monotonic()
        if now - start > 3.0 and not clip_sent:
            clip_sent = True
            send(CH_CONTROL, 0, clip_payload("Текст из mock-агента: буфер обмена работает"))
        if now >= next_cursor:
            next_cursor = now + 0.033
            angle = (now - start) * 1.6
            nx = int((0.5 + 0.35 * math.cos(angle)) * 65535)
            ny = int((0.5 + 0.35 * math.sin(angle)) * 65535)
            send(CH_CURSOR, FLAG_DROPPABLE, struct.pack(">HHBB", nx, ny, 1, 0))
        if now < next_at:
            time.sleep(min(0.01, next_at - now))
            continue
        index = sent % len(frames)
        payload = struct.pack(">QQ", sent, int((now - start) * 1_000_000)) + frames[index]
        flags = FLAG_DROPPABLE | (FLAG_KEYFRAME if keyframes[index] else 0)
        try:
            send(CH_VIDEO, flags, payload)
        except OSError:
            break
        sent += 1
        next_at += 1.0 / args.fps
        if sent % 60 == 0:
            print(
                f"[mock] кадров: {sent}, движений от клиента: {stats['moves']}, "
                f"пингов: {stats['pings']}, курсор: {stats['last']}",
                flush=True,
            )
    stop.set()
    sock.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
