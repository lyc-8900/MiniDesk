"""Optional Discord guild voice-state observer. Tokens stay on the host."""
import json
import threading
from pathlib import Path

_lock = threading.Lock()
_status = "unavailable"


def _set_status(value):
    global _status
    with _lock:
        _status = value


def get_status():
    with _lock:
        return _status


def voice_status(state):
    if state is None or state.channel is None:
        return "not_in_voice"
    if state.mute:
        return "server_muted"
    if state.self_deaf or state.deaf:
        return "deafened"
    return "muted" if state.self_mute else "open"


def start():
    path = Path.home() / ".minidesk" / "discord.json"
    if not path.is_file():
        return
    try:
        config = json.loads(path.read_text(encoding="utf-8"))
        token = config["bot_token"]
        guild_id = int(config["guild_id"])
        user_id = int(config["user_id"])
        if not isinstance(token, str) or not token or guild_id <= 0 or user_id <= 0:
            raise ValueError()
        import discord
    except (OSError, ValueError, KeyError, TypeError, ImportError):
        print("Discord 狀態設定無效或缺少 discord.py，狀態維持未知。")
        return

    intents = discord.Intents.none()
    intents.guilds = True
    intents.voice_states = True
    client = discord.Client(intents=intents)

    def refresh():
        guild = client.get_guild(guild_id)
        if guild is None or guild.unavailable:
            _set_status("unavailable")
            return
        for channel in list(guild.voice_channels) + list(guild.stage_channels):
            state = channel.voice_states.get(user_id)
            if state is not None:
                _set_status(voice_status(state))
                return
        _set_status("not_in_voice")

    @client.event
    async def on_ready():
        refresh()

    @client.event
    async def on_resumed():
        refresh()

    @client.event
    async def on_disconnect():
        _set_status("unavailable")

    @client.event
    async def on_guild_unavailable(guild):
        if guild.id == guild_id:
            _set_status("unavailable")

    @client.event
    async def on_guild_available(guild):
        if guild.id == guild_id and client.is_ready():
            refresh()

    @client.event
    async def on_voice_state_update(member, before, after):
        if member.guild.id == guild_id and member.id == user_id:
            _set_status(voice_status(after))

    def run():
        import asyncio
        try:
            asyncio.run(client.start(token))
        except Exception:
            _set_status("unavailable")
            print("Discord 狀態連線失敗，請檢查機器人設定及伺服器權限。")

    threading.Thread(target=run, daemon=True).start()
