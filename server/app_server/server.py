"""GPU 서버: 폰이 보낸 프레임을 받아 탐지 + 추적 + 거리 + 위험 판단을 계산하고, 결과와 단계별 시간을 돌려준다.

실행: install_service.sh로 등록한 glass-server 서비스가 부팅 때 자동으로 띄운다.
    손으로 켤 때 (glass_server 환경): uvicorn server:app --host 0.0.0.0 --port 8000

전송 형식 (이진 메시지 = 22바이트 헤더(빅엔디안) + JPEG)
    ">BBIQHHI" = version, orientation, frame_id, captured_at_ms, width, height, image_length
응답 (텍스트 JSON)
    frame_id, timestamp_ms, width, height, processing_ms, server_ms{...}, detections[...], decision{...}
    decision: decision_logic.DecisionEngine.update()의 결과 그대로 (status, reason, target, objects, command)
              objects[i]는 detections[i]에 대한 판단 (경로 겹침, 등급, 방향). decision.py 참고
"""
import asyncio
import json
import logging
import struct
import time
from contextlib import asynccontextmanager

from fastapi import FastAPI, WebSocket

from decision import build_decider
from pipeline import build_pipeline

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
log = logging.getLogger("server")

HEADER = struct.Struct(">BBIQHHI")
PROTOCOL_VERSION = 1
MAX_QUEUE = 4  # 처리가 밀릴 때 이 개수를 넘으면 가장 오래된 프레임부터 버린다


class ProtocolError(Exception):
    pass


@asynccontextmanager
async def lifespan(app: FastAPI):
    app.state.pipeline = build_pipeline()
    app.state.decider = build_decider()
    log.info("파이프라인 준비 완료: %s", app.state.pipeline.info())
    yield


app = FastAPI(lifespan=lifespan)


@app.get("/health")
def health():
    decider = app.state.decider
    return {"ok": True, "pipeline": app.state.pipeline.info(),
            "decision": decider.info() if decider else {"enabled": False}}


def _ms(value):
    return None if value is None else round(value, 1)


def handle_frame(pipeline, data: bytes, t_recv: float, decider=None) -> str:
    """프레임 한 장을 처리해서 응답 JSON 문자열을 만든다. (작업 스레드에서 실행)"""
    t_start = time.perf_counter()
    queue_ms = (t_start - t_recv) * 1000

    if len(data) < HEADER.size:
        raise ProtocolError("헤더가 너무 짧음")
    version, _orientation, frame_id, captured_at_ms, _w, _h, length = HEADER.unpack_from(data)
    if version != PROTOCOL_VERSION:
        raise ProtocolError(f"지원하지 않는 프로토콜 버전: {version}")
    jpeg = data[HEADER.size : HEADER.size + length]
    if len(jpeg) != length:
        raise ProtocolError("이미지 길이가 헤더와 다름")

    try:
        result = pipeline.process(jpeg)
    except Exception as e:  # 모델/디코딩 오류: 연결은 유지하고 빈 결과를 돌려준다
        log.exception("프레임 %s 처리 실패", frame_id)
        total_ms = (time.perf_counter() - t_recv) * 1000
        return json.dumps(
            {
                "protocol_version": PROTOCOL_VERSION,
                "frame_id": frame_id,
                "timestamp_ms": captured_at_ms,
                "processing_ms": _ms(total_ms),
                "error": f"{type(e).__name__}: {e}",
                "detections": [],
            }
        )

    t_post = time.perf_counter()
    detections = []
    for d in result.detections:
        x1, y1, x2, y2 = d["bbox"]
        depth = d["depth_median"]
        detections.append(
            {
                "track_id": d["track_id"],
                "class_id": d["class_id"],
                "class_name": d["class_name"],
                "conf": round(d["conf"], 3),
                "bbox": [round(v, 1) for v in d["bbox"]],
                "bbox_area": round(max(0.0, x2 - x1) * max(0.0, y2 - y1)),
                "depth_median": None if depth is None else round(depth, 2),
                "depth_fresh": d.get("depth_fresh", True),
            }
        )
    post_ms = (time.perf_counter() - t_post) * 1000

    # 위험 판단: decision_logic 엔진에 이 프레임의 결과를 그대로 넘긴다
    decision, decision_ms = None, None
    if decider is not None:
        try:
            decision, decision_ms = decider.decide(frame_id, result.width, result.height, detections, captured_at_ms)
        except Exception as e:  # 판단 오류가 나도 탐지·거리 결과는 보낸다
            log.exception("프레임 %s 판단 실패", frame_id)
            decision = {"status": "error", "reason": f"{type(e).__name__}: {e}", "target": None, "objects": [],
                        "command": None}
    total_ms = (time.perf_counter() - t_recv) * 1000  # 수신 시점부터 응답 직전까지 (대기·판단 포함)

    return json.dumps(
        {
            "protocol_version": PROTOCOL_VERSION,
            "frame_id": frame_id,
            "timestamp_ms": captured_at_ms,
            "width": result.width,
            "height": result.height,
            "processing_ms": _ms(total_ms),
            "server_ms": {
                "queue": _ms(queue_ms),
                "decode": _ms(result.decode_ms),
                "detect_track": _ms(result.detect_track_ms),
                "depth": _ms(result.depth_ms),
                "post": _ms(post_ms),
                "decision": _ms(decision_ms),
                "total": _ms(total_ms),
            },
            "detections": detections,
            "decision": decision,
        },
        ensure_ascii=False,
    )


async def _worker(ws: WebSocket, pipeline, decider, queue: asyncio.Queue):
    while True:
        t_recv, data = await queue.get()
        try:
            text = await asyncio.to_thread(handle_frame, pipeline, data, t_recv, decider)
        except ProtocolError as e:
            log.warning("프로토콜 오류, 연결을 닫습니다: %s", e)
            await ws.close(code=1003)
            return
        await ws.send_text(text)


@app.websocket("/ws")
async def ws_endpoint(ws: WebSocket):
    await ws.accept()
    pipeline = ws.app.state.pipeline
    pipeline.reset()  # 새 연결마다 추적기를 새로 시작한다. 한 번에 폰 1대만 쓴다고 가정.
    decider = ws.app.state.decider
    if decider is not None:
        decider.reset()  # 판단 엔진도 새로 시작 (이전 대상·프레임 번호를 지운다)
    queue: asyncio.Queue = asyncio.Queue()
    worker = asyncio.create_task(_worker(ws, pipeline, decider, queue))
    try:
        while not worker.done():
            msg = await ws.receive()
            if msg["type"] == "websocket.disconnect":
                break
            data = msg.get("bytes")
            if data is None:
                continue
            if queue.qsize() >= MAX_QUEUE:
                queue.get_nowait()
            queue.put_nowait((time.perf_counter(), data))
    finally:
        worker.cancel()
