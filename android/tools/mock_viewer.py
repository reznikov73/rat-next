#!/usr/bin/env python3
"""Мини-вьюер для проверки агент-режима телефона (волна 1).

Подключается к relay как настоящий вьюер (`CONNECT <id>`), разбирает mux-кадры,
пишет Annex-B в файл, отвечает на... ничего не ждёт — сам шлёт Ping, как
`crates/session/viewer.rs`, и считает RTT по Pong.

Всё строго по docs/agent-mode-protocol.md; формат не додумывается.

Пример:
    python tools/mock_viewer.py --relay 193.7.203.222:8889 --id 123456 \
        --seconds 15 --out agent_stream.h264
"""

import argparse
import socket
import struct
import sys
import time

MUX_HEADER = 11
CH_CONTROL = 0
CH_INPUT = 1
CH_VIDEO = 3
CH_CURSOR = 2

FLAG_KEYFRAME = 0x01

META_SESSION_INFO = 1
META_MONITORS = 3


def read_line(sock):
    out = b""
    while not out.endswith(b"\n"):
        b = sock.recv(1)
        if not b:
            return None
        out += b
        if len(out) > 256:
            raise ValueError("слишком длинная строка relay")
    return out.decode("utf-8", "replace").strip()


def parse_varint(data, pos):
    result = 0
    shift = 0
    while pos < len(data) and shift < 64:
        b = data[pos]
        result |= (b & 0x7F) << shift
        pos += 1
        if not (b & 0x80):
            return result, pos
        shift += 7
    raise ValueError("битый varint")


def parse_envelope(data):
    """Envelope{ver=1; request_id=2; hello=10; ping=11; pong=12}."""
    pos = 0
    request_id = 0
    kind = None
    nonce = 0
    caps = []
    while pos < len(data):
        tag, pos = parse_varint(data, pos)
        field = tag >> 3
        wire = tag & 7
        if wire == 0:
            value, pos = parse_varint(data, pos)
            if field == 2:
                request_id = value
        elif wire == 2:
            length, pos = parse_varint(data, pos)
            body = data[pos:pos + length]
            pos += length
            if field == 10:
                kind = "hello"
                caps = parse_hello(body)
            elif field == 11:
                kind = "ping"
                nonce = parse_first_varint(body)
            elif field == 12:
                kind = "pong"
                nonce = parse_first_varint(body)
        else:
            raise ValueError("wire type %d" % wire)
    return kind, request_id, nonce, caps


def parse_hello(body):
    caps = []
    pos = 0
    while pos < len(body):
        tag, pos = parse_varint(body, pos)
        field = tag >> 3
        wire = tag & 7
        if wire == 2:
            length, pos = parse_varint(body, pos)
            value = body[pos:pos + length].decode("utf-8", "replace")
            if field == 1:
                caps.insert(0, "version=" + value)
            elif field == 2:
                caps.append(value)
            pos += length
        elif wire == 0:
            _, pos = parse_varint(body, pos)
    return caps


def parse_first_varint(body):
    if not body:
        return 0
    tag, pos = parse_varint(body, 0)
    if (tag >> 3) != 1:
        return 0
    value, _ = parse_varint(body, pos)
    return value


def envelope_ping(request_id):
    inner = bytes([0x08]) + encode_varint(request_id)
    return (
        bytes([0x08, 0x01])
        + encode_varint(request_id)
        + bytes([0x5A])
        + encode_varint(len(inner))
        + inner
    )


def encode_varint(value):
    out = bytearray()
    while True:
        low = value & 0x7F
        value >>= 7
        if value:
            out.append(low | 0x80)
        else:
            out.append(low)
            return bytes(out)


def split_nals(data):
    """[(тип, длина)] по 3- и 4-байтовым старт-кодам."""
    nals = []
    i = 0
    marks = []
    while i + 3 <= len(data):
        if data[i] == 0 and data[i + 1] == 0 and data[i + 2] == 1:
            marks.append(i)
            i += 3
        else:
            i += 1
    for k, mark in enumerate(marks):
        header = mark + 3
        if header >= len(data):
            continue
        end = marks[k + 1] if k + 1 < len(marks) else len(data)
        nals.append((data[header] & 0x1F, end - (mark + 3)))
    return nals


def pack_input(events):
    """Пачка ввода: count u16 + события (input.rs:104)."""
    out = bytearray(struct.pack(">H", len(events)))
    for tag, body in events:
        out.append(tag)
        out.extend(body)
    return bytes(out)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--relay", required=True, help="host:port")
    parser.add_argument("--id", required=True)
    parser.add_argument("--seconds", type=int, default=10)
    parser.add_argument("--out", default=None, help="куда писать Annex-B")
    parser.add_argument("--tap", action="store_true", help="послать тап в центр через 3 с")
    parser.add_argument(
        "--tap-at",
        default=None,
        help="тап в точку: нормированные 0..65535 через запятую (x,y)",
    )
    parser.add_argument("--key", type=int, default=None, help="VK клавиши (down+up)")
    parser.add_argument(
        "--wheel",
        type=int,
        default=None,
        help="прокрутка колесом в точке центра (знак как dy в протоколе)",
    )
    parser.add_argument(
        "--swipe",
        default=None,
        help="свайп: x1,y1,x2,y2 в нормированных 0..65535",
    )
    parser.add_argument("--ping", action="store_true", help="слать Ping раз в секунду")
    args = parser.parse_args()

    host, port = args.relay.rsplit(":", 1)
    sock = socket.create_connection((host, int(port)), timeout=8)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    sock.sendall(("CONNECT %s\n" % args.id).encode())
    answer = read_line(sock)
    if answer is None or not answer.startswith("OK"):
        print("FAIL: relay ответил: %r" % answer)
        return 2
    print("relay: OK, сессия началась")
    t_session = time.monotonic()

    out = open(args.out, "wb") if args.out else None
    stats = {
        "frames": 0,
        "keyframes": 0,
        "bytes": 0,
        "first_key": None,
        "sps": 0,
        "pps": 0,
        "idr": 0,
        "input_seen": 0,
        "cursor": 0,
        "cursor_last": (0, 0, 0),
        "pong": 0,
        "rtt": None,
        "e2e": [],
    }
    session_info = None
    monitors = None
    ping_id = 0
    ping_sent_at = {}
    tap_sent = False

    sock.settimeout(0.2)
    deadline = time.time() + args.seconds
    buf = b""
    last_ping_at = time.time()
    try:
        while time.time() < deadline:
            # Ping раз в секунду — как вьюер на Rust (viewer.rs:310)
            now = time.time()
            if args.ping and now - last_ping_at >= 1.0:
                ping_id += 1
                ping_sent_at[ping_id] = now
                last_ping_at = now
                frame = bytes([1, CH_CONTROL, 0]) + struct.pack(">II", ping_id, len(envelope_ping(ping_id))) + envelope_ping(ping_id)
                sock.sendall(frame)
            if args.key is not None and not tap_sent and time.time() > deadline - args.seconds + 3:
                events = [
                    (4, struct.pack(">HB", args.key, 1)),
                    (4, struct.pack(">HB", args.key, 0)),
                ]
                payload = pack_input(events)
                frame = bytes([1, CH_INPUT, 0]) + struct.pack(">II", 0, len(payload)) + payload
                sock.sendall(frame)
                print("вьюер: клавиша 0x%02X отправлена" % args.key)
                tap_sent = True
            if args.wheel is not None and not tap_sent and time.time() > deadline - args.seconds + 3:
                events = [(3, struct.pack(">hhHH", 0, args.wheel, 32767, 32767))]
                payload = pack_input(events)
                frame = bytes([1, CH_INPUT, 0]) + struct.pack(">II", 0, len(payload)) + payload
                sock.sendall(frame)
                print("вьюер: колесо %+d отправлено" % args.wheel)
                tap_sent = True
            if args.swipe is not None and not tap_sent and time.time() > deadline - args.seconds + 3:
                x1, y1, x2, y2 = (int(v) for v in args.swipe.split(","))
                steps = [(x1 + (x2 - x1) * i // 6, y1 + (y2 - y1) * i // 6) for i in range(1, 7)]
                events = [(2, bytes([0, 1]) + struct.pack(">HH", x1, y1))]
                events += [(1, struct.pack(">HH", x, y)) for x, y in steps]
                events += [(2, bytes([0, 0]) + struct.pack(">HH", x2, y2))]
                payload = pack_input(events)
                frame = bytes([1, CH_INPUT, 0]) + struct.pack(">II", 0, len(payload)) + payload
                sock.sendall(frame)
                print("вьюер: свайп отправлен")
                tap_sent = True
            if (args.tap or args.tap_at) and not tap_sent and time.time() > deadline - args.seconds + 3:
                if args.tap_at:
                    nx, ny = (int(v) for v in args.tap_at.split(","))
                else:
                    nx = ny = 32767
                events = [
                    (2, bytes([0, 1]) + struct.pack(">HH", nx, ny)),
                    (2, bytes([0, 0]) + struct.pack(">HH", nx, ny)),
                ]
                payload = pack_input(events)
                frame = bytes([1, CH_INPUT, 0]) + struct.pack(">II", 0, len(payload)) + payload
                sock.sendall(frame)
                print("вьюер: тап отправлен (%d,%d)" % (nx, ny))
                tap_sent = True
            try:
                chunk = sock.recv(65536)
                if not chunk:
                    print("relay закрыл соединение")
                    break
                buf += chunk
            except socket.timeout:
                continue
            while len(buf) >= MUX_HEADER:
                ver, ch, flags, seq, length = struct.unpack(">BBBII", buf[:MUX_HEADER])
                if ver != 1:
                    print("FAIL: mux версия %d" % ver)
                    return 2
                if len(buf) < MUX_HEADER + length:
                    break
                payload = buf[MUX_HEADER:MUX_HEADER + length]
                buf = buf[MUX_HEADER + length:]
                if ch == CH_CONTROL:
                    if payload[:1] == b"\xAA":
                        kind = payload[1] if len(payload) > 1 else 0
                        if kind == META_SESSION_INFO:
                            session_info = struct.unpack(">hhHHhhHHH", payload[2:20])
                            print("SessionInfo:", session_info)
                        elif kind == META_MONITORS:
                            n = payload[2]
                            monitors = [
                                struct.unpack(">HHH", payload[3 + i * 6:9 + i * 6]) for i in range(n)
                            ]
                            print("Monitors:", monitors)
                        else:
                            print("meta тип %d, %d байт" % (kind, len(payload)))
                    else:
                        kind, request_id, nonce, caps = parse_envelope(payload)
                        if kind == "hello":
                            print("Hello:", ", ".join(caps))
                        elif kind == "ping":
                            print("Ping id=%d (агент не должен сам слать Ping!)" % request_id)
                        elif kind == "pong":
                            stats["pong"] += 1
                            sent = ping_sent_at.pop(request_id, None)
                            if sent is not None:
                                stats["rtt"] = (time.time() - sent) * 1000
                elif ch == CH_VIDEO:
                    frame_id, ts = struct.unpack(">QQ", payload[:16])
                    # e2e как в viewer.rs:246 — своё время с подключения минус ts кадра.
                    stats["e2e"].append(
                        max(0.0, (time.monotonic() - t_session) * 1_000_000 - ts) / 1000.0
                    )
                    h264 = payload[16:]
                    stats["frames"] += 1
                    stats["bytes"] += len(h264)
                    if flags & FLAG_KEYFRAME:
                        stats["keyframes"] += 1
                    types = split_nals(h264)
                    has_sps = any(t == 7 for t, _ in types)
                    has_pps = any(t == 8 for t, _ in types)
                    has_idr = any(t == 5 for t, _ in types)
                    if has_sps:
                        stats["sps"] += 1
                    if has_pps:
                        stats["pps"] += 1
                    if has_idr:
                        stats["idr"] += 1
                    if stats["first_key"] is None:
                        stats["first_key"] = has_idr and has_sps and has_pps
                        print("первый кадр: id=%d %d байт, idr=%s sps=%s pps=%s" % (
                            frame_id, len(h264), has_idr, has_sps, has_pps))
                    if out:
                        out.write(h264)
                elif ch == CH_INPUT:
                    pass  # агент ввод не присылает
                elif ch == CH_CURSOR:
                    if len(payload) >= 6:
                        cx, cy = struct.unpack(">HH", payload[0:4])
                        stats["cursor"] += 1
                        stats["cursor_last"] = (cx, cy, payload[4])
    finally:
        sock.close()
        if out:
            out.close()

    print()
    print("=== сводка за %d c ===" % args.seconds)
    print("кадров: %d (ключевых: %d)" % (stats["frames"], stats["keyframes"]))
    print("SPS: %d  PPS: %d  IDR: %d" % (stats["sps"], stats["pps"], stats["idr"]))
    print("первый кадр сразу IDR+SPS+PPS: %s" % stats["first_key"])
    print("байт видео: %d (%.1f Мбит/с)" % (
        stats["bytes"], stats["bytes"] * 8 / args.seconds / 1_000_000))
    if stats["cursor"]:
        cx, cy, vis = stats["cursor_last"]
        print("курсор: %d пакетов, последний (%d,%d) visible=%d" % (stats["cursor"], cx, cy, vis))
    else:
        print("курсор: пакетов нет")
    if stats["rtt"] is not None:
        print("RTT: %.0f мс (pong=%d)" % (stats["rtt"], stats["pong"]))
    if stats["e2e"]:
        e2e = sorted(stats["e2e"])
        print(
            "e2e: avg %.0f мс, p50 %.0f, p95 %.0f, max %.0f"
            % (
                sum(e2e) / len(e2e),
                e2e[len(e2e) // 2],
                e2e[min(len(e2e) - 1, int(len(e2e) * 0.95))],
                e2e[-1],
            )
        )
    if session_info:
        print("SessionInfo ок: %dx%d" % (session_info[2], session_info[3]))
    ok = stats["frames"] > 0 and stats["first_key"] and stats["sps"] > 0
    print("VERDICT:", "OK" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
