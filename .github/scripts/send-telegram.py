#!/usr/bin/env python3
"""Send one or more release files (up to 2GB each) to Telegram via Bot MTProto.

Designed for GitHub Actions on Linux and Windows runners:
  - Uses Telethon MemorySession so no session file is persisted on the runner
    and bot token changes take effect immediately.
  - Forces MTProto port 80 (or TG_MTPROTO_PORT) across initial connections,
    DC migrations, and upload workers to avoid transparent TLS proxies on 443.

Required environment variables:
  - TELEGRAM_BOT_TOKEN
  - TELEGRAM_CHAT_ID (or --chat-id)
  - TG_API_ID
  - TG_API_HASH
"""
import argparse
import asyncio
import copy
import os
from pathlib import Path
import sys
import time

from telethon import TelegramClient
from telethon.network.connection import ConnectionTcpAbridged
from telethon.sessions import MemorySession

MAX_BYTES = 2000 * 1024 * 1024  # Telegram non-premium limit (~2 GB)
DEFAULT_PORT = 80
MAX_CAPTION_LEN = 1024


def format_size(num: int) -> str:
    val = float(num)
    for unit in ("B", "KB", "MB", "GB"):
        if val < 1024 or unit == "GB":
            return f"{val:.1f}{unit}" if unit != "B" else f"{int(val)}B"
        val /= 1024
    return f"{val:.1f}GB"


def parse_peer(raw: str):
    raw = raw.strip()
    if raw.lstrip("-").isdigit():
        return int(raw)
    return raw


def force_mtproto_port(client: TelegramClient, port: int) -> None:
    """Keep initial connection, DC migrations, and upload workers off port 443."""
    orig_get_dc = client._get_dc

    async def patched_get_dc(dc_id, cdn=False):
        dc = copy.copy(await orig_get_dc(dc_id, cdn=cdn))
        dc.port = port
        return dc

    client._get_dc = patched_get_dc
    if client.session.server_address:
        client.session.set_dc(client.session.dc_id, client.session.server_address, port)
    else:
        client.session.set_dc(2, "149.154.167.51", port)


def build_caption(base_caption: str, file_path: Path, size: int, multi: bool) -> str:
    if not base_caption:
        text = f"{file_path.name} ({format_size(size)})"
    elif multi:
        text = f"{file_path.name} ({format_size(size)})\n{base_caption}"
    else:
        text = base_caption
    return text[:MAX_CAPTION_LEN]


async def main() -> int:
    parser = argparse.ArgumentParser(description="Send file(s) to Telegram via Bot MTProto")
    parser.add_argument("files", nargs="+", help="Path(s) to file(s) to send")
    parser.add_argument("--caption", default="", help="Optional caption")
    parser.add_argument("--chat-id", default="", help="Override TELEGRAM_CHAT_ID")
    args = parser.parse_args()

    resolved_files: list[tuple[Path, int]] = []
    for raw_path in args.files:
        file_path = Path(raw_path).expanduser().resolve()
        if not file_path.is_file():
            print(f"Error: file not found -> {file_path}", file=sys.stderr)
            return 1
        size = file_path.stat().st_size
        if size <= 0:
            print(f"Error: file is empty -> {file_path}", file=sys.stderr)
            return 1
        if size > MAX_BYTES:
            print(f"Error: file exceeds 2GB limit ({format_size(size)}) -> {file_path}", file=sys.stderr)
            return 1
        resolved_files.append((file_path, size))

    bot_token = os.environ.get("TELEGRAM_BOT_TOKEN", "").strip()
    api_id_raw = os.environ.get("TG_API_ID", "").strip()
    api_hash = os.environ.get("TG_API_HASH", "").strip()
    target_raw = (args.chat_id or os.environ.get("TELEGRAM_CHAT_ID", "")).strip()

    missing = []
    if not bot_token:
        missing.append("TELEGRAM_BOT_TOKEN")
    if not target_raw:
        missing.append("TELEGRAM_CHAT_ID")
    if not api_id_raw:
        missing.append("TG_API_ID")
    if not api_hash:
        missing.append("TG_API_HASH")
    if missing:
        print(f"Error: missing required environment variables: {', '.join(missing)}", file=sys.stderr)
        return 1

    try:
        api_id = int(api_id_raw)
    except ValueError:
        print("Error: TG_API_ID must be an integer", file=sys.stderr)
        return 1

    port = int(os.environ.get("TG_MTPROTO_PORT", str(DEFAULT_PORT)).strip() or DEFAULT_PORT)
    target = parse_peer(target_raw)

    client = TelegramClient(
        MemorySession(),
        api_id,
        api_hash,
        connection=ConnectionTcpAbridged,
        timeout=30,
        connection_retries=5,
        retry_delay=2,
    )
    force_mtproto_port(client, port)

    multi = len(resolved_files) > 1
    try:
        await client.start(bot_token=bot_token)
        entity = await client.get_input_entity(target)
        for file_path, size in resolved_files:
            caption = build_caption(args.caption, file_path, size, multi)
            t0 = time.monotonic()
            msg = await client.send_file(
                entity,
                str(file_path),
                caption=caption,
                force_document=True,
            )
            elapsed = time.monotonic() - t0
            speed_mb = (size / (1024 * 1024)) / max(elapsed, 0.001)
            print(
                f"OK msg_id={msg.id} dc={client.session.dc_id}:{client.session.port} "
                f"file={file_path.name} size={format_size(size)} "
                f"elapsed={elapsed:.1f}s speed={speed_mb:.2f}MB/s"
            )
        return 0
    finally:
        await client.disconnect()


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
