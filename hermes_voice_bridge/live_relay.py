"""Gemini Live voice front for the glasses: the phone streams the glasses mic here, Gemini Live
answers by voice in real time, and anything that needs the agent (the local Hermes) becomes a tool
call to the Hermes API. The Gemini key never leaves the notebook.

Protocol (WebSocket, ``Authorization: Bearer <BRIDGE_API_KEY>``):
  phone -> relay  binary: PCM16 mono 16 kHz mic audio
                  text:   {"type": "stop"}
  relay -> phone  binary: PCM16 mono 24 kHz speech
                  text:   {"type": "ready" | "interrupted" | "turn_complete" | "tool_start" |
                           "tool_end" | "user" | "model" | "error", "text": "..."}
Runs in the Hermes venv (google-genai + websockets).
"""
from __future__ import annotations

import asyncio
import hmac
import json
import logging
import os
import time

import websockets
from google import genai
from google.genai import types
from websockets.asyncio.server import ServerConnection, serve

from .hermes import HermesClient, HermesError

log = logging.getLogger("live_relay")

MODEL = os.environ.get("GEMINI_LIVE_MODEL", "gemini-4-live")
VOICE = os.environ.get("GEMINI_LIVE_VOICE", "Charon")
PORT = int(os.environ.get("LIVE_PORT", "8791"))

# Names are configurable so a personal setup stays out of the code (.env: AGENT_NAME, OWNER_NAME).
AGENT = os.environ.get("AGENT_NAME", "Hermes").strip() or "Hermes"
OWNER = os.environ.get("OWNER_NAME", "").strip()
LANGUAGE = os.environ.get("GEMINI_LIVE_LANGUAGE", "pt-BR")
LOG_DIR = os.path.expanduser(os.environ.get("LIVE_LOG_DIR", "."))
_owner = f" do {OWNER}" if OWNER else ""
_user = OWNER or "o usuário"

SYSTEM = f"""Você é a voz do {AGENT}, o assistente pessoal{_owner}, falando pelo óculos.
REGRA MAIS IMPORTANTE: se a fala começar pelo nome {AGENT} (ou algo parecido, como {AGENT}o, {AGENT}i, ao Fred),
é um chamado direto ao {AGENT}. Nesse caso você NÃO responde nada por conta própria, mesmo sabendo a resposta,
mesmo que seja só a data, a hora ou uma conta: diga só "Deixa eu ver com o {AGENT}." e chame ask_agent com o pedido.
Se vier só o nome, sem pedido, responda apenas "Pois não?" e espere.
Fale sempre em português do Brasil, natural, curto e direto, como numa conversa. Sem listas, sem markdown.
Responda você mesmo só conversa leve e conhecimento geral que você sabe com certeza.
Tudo o que envolver o trabalho, a agenda, os agentes, os arquivos, mensagens, clientes, números, o computador
ou qualquer ação de {_user}: chame a ferramenta ask_agent com o pedido completo, nas palavras de {_user},
e antes diga só algo curto como "Deixa eu ver com o {AGENT}." Depois leia a resposta de forma natural.
Nunca invente dado pessoal. Se o {AGENT} pedir confirmação, repita a pergunta e só confirme se ouvir sim."""

TOOL = types.Tool(function_declarations=[types.FunctionDeclaration(
    name="ask_agent",
    description=(
        "Passa um pedido ao agente no computador (Hermes), que tem acesso às ferramentas, "
        "arquivos, agentes, agenda e contas. Devolve a resposta do agente em texto."
    ),
    parameters={
        "type": "object",
        "properties": {"pedido": {"type": "string", "description": "O pedido completo, nas palavras de quem falou."}},
        "required": ["pedido"],
    },
)])


def _config() -> types.LiveConnectConfig:
    return types.LiveConnectConfig(
        response_modalities=["AUDIO"],
        speech_config=types.SpeechConfig(
            voice_config=types.VoiceConfig(
                prebuilt_voice_config=types.PrebuiltVoiceConfig(voice_name=VOICE)
            ),
            language_code=LANGUAGE,
        ),
        system_instruction=SYSTEM,
        tools=[TOOL],
        input_audio_transcription={},
        output_audio_transcription={},
    )


class Relay:
    def __init__(self) -> None:
        self.bridge_key = os.environ["BRIDGE_API_KEY"].strip()
        self.gemini = genai.Client(api_key=os.environ["GEMINI_API_KEY"].strip())
        self.hermes = HermesClient(
            os.environ.get("HERMES_BASE_URL", "http://127.0.0.1:8642"),
            os.environ.get("HERMES_API_KEY", ""),
            timeout=180.0,
        )

    def _authorized(self, ws: ServerConnection) -> bool:
        header = ws.request.headers.get("Authorization", "") if ws.request else ""
        token = header.removeprefix("Bearer ").strip()
        return bool(token) and hmac.compare_digest(token, self.bridge_key)

    async def handle(self, ws: ServerConnection) -> None:
        if not self._authorized(ws):
            await ws.close(4401, "unauthorized")
            return
        peer = ws.remote_address
        if ws.request and ws.request.path.startswith("/log"):
            # The phone uploads its own logcat here when ADB is out of reach.
            with open(os.path.join(LOG_DIR, "phone.log"), "a") as out:
                async for message in ws:
                    out.write(f"===== {time.strftime('%H:%M:%S')} =====\n{message}\n")
            return
        started = time.time()
        hermes_session: list[str | None] = [None]
        log.info("session start %s model=%s", peer, MODEL)
        try:
            async with self.gemini.aio.live.connect(model=MODEL, config=_config()) as live:
                await ws.send(json.dumps({"type": "ready"}))
                stats = {'last_loud': 0.0, 'first_audio': None}
                uplink = asyncio.create_task(self._uplink(ws, live, stats))
                downlink = asyncio.create_task(self._downlink(ws, live, hermes_session, stats))
                done, pending = await asyncio.wait({uplink, downlink}, return_when=asyncio.FIRST_COMPLETED)
                for task in pending:
                    task.cancel()
                for task in done:
                    if task.exception() and not isinstance(task.exception(), websockets.ConnectionClosed):
                        raise task.exception()
        except websockets.ConnectionClosed:
            pass
        except Exception as exc:  # noqa: BLE001 - report every failure to the phone
            log.exception("session failed")
            try:
                await ws.send(json.dumps({"type": "error", "text": str(exc)[:200]}))
            except Exception:  # noqa: BLE001
                pass
        finally:
            log.info("session end %s after %.0fs (close %s %s)", peer, time.time() - started, ws.close_code, ws.close_reason)

    async def _uplink(self, ws: ServerConnection, live, stats: dict) -> None:
        import array, math
        total = 0
        peak = 0.0
        last_report = time.time()
        async for message in ws:
            if isinstance(message, bytes):
                total += len(message)
                samples = array.array("h", message[: len(message) // 2 * 2])
                if samples:
                    rms = math.sqrt(sum(x * x for x in samples) / len(samples))
                    peak = max(peak, rms)
                    if rms > 800:
                        stats["last_loud"] = time.time()
                        stats["first_audio"] = None
                if time.time() - last_report > 3:
                    log.info("uplink: %.1fs de áudio recebidos, volume máximo %.0f", total / 32000, peak)
                    last_report = time.time()
                    peak = 0.0
                await live.send_realtime_input(
                    audio=types.Blob(data=message, mime_type="audio/pcm;rate=16000")
                )
            else:
                if json.loads(message).get("type") == "stop":
                    return

    async def _downlink(self, ws: ServerConnection, live, hermes_session: list[str | None], stats: dict) -> None:
        heard, said = [], []
        heard_at = first_audio = None
        while True:
            async for msg in live.receive():
                if msg.data:
                    if first_audio is None and heard_at is not None:
                        first_audio = time.time()
                    if stats["first_audio"] is None and stats["last_loud"]:
                        stats["first_audio"] = time.time()
                        log.info("voz do Gemini começou %.1fs depois do fim da fala", stats["first_audio"] - stats["last_loud"])
                    await ws.send(msg.data)
                content = msg.server_content
                if content:
                    if content.interrupted:
                        await ws.send(json.dumps({"type": "interrupted"}))
                    if content.input_transcription and content.input_transcription.text:
                        heard.append(content.input_transcription.text)
                        heard_at = time.time()
                        await ws.send(json.dumps({"type": "user", "text": content.input_transcription.text}))
                    if content.output_transcription and content.output_transcription.text:
                        said.append(content.output_transcription.text)
                        await ws.send(json.dumps({"type": "model", "text": content.output_transcription.text}))
                    if content.turn_complete:
                        delay = f"{first_audio - heard_at:.1f}s" if first_audio and heard_at else "?"
                        log.info("turn: voz em %s depois da última palavra ouvida | usuário: %s | Gemini: %s",
                                 delay, "".join(heard).strip(), "".join(said).strip())
                        heard, said = [], []
                        heard_at = first_audio = None
                        await ws.send(json.dumps({"type": "turn_complete"}))
                if msg.tool_call:
                    responses = []
                    for call in msg.tool_call.function_calls or []:
                        responses.append(await self._run_tool(ws, call, hermes_session))
                    await live.send_tool_response(function_responses=responses)

    async def _run_tool(self, ws: ServerConnection, call, hermes_session: list[str | None]):
        pedido = str((call.args or {}).get("pedido") or "").strip()
        log.info("agent <- %s", pedido)
        await ws.send(json.dumps({"type": "tool_start", "text": pedido}))
        t0 = time.time()
        try:
            reply, hermes_session[0] = await asyncio.to_thread(
                self.hermes.turn, pedido, hermes_session[0], "pt"
            )
            result = {"resposta": reply}
        except (HermesError, OSError, ValueError) as exc:
            log.warning("agent failed: %s", exc)
            result = {"erro": f"O agente não respondeu: {exc}"}
        log.info("agent -> %.1fs %s", time.time() - t0, str(result)[:200])
        await ws.send(json.dumps({"type": "tool_end", "text": result.get("resposta", "")}))
        return types.FunctionResponse(id=call.id, name=call.name, response=result)


async def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    relay = Relay()
    host = os.environ.get("BRIDGE_HOST", "127.0.0.1")
    async with serve(relay.handle, host, PORT, max_size=2**20, ping_interval=20):
        log.info("live relay on ws://%s:%d model=%s voice=%s", host, PORT, MODEL, VOICE)
        await asyncio.Future()


if __name__ == "__main__":
    asyncio.run(main())
