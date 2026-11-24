"""시연 기록 서버: app_server/server.py와 똑같이 동작하면서, 시연 하나마다 폴더를 만들어
받은 프레임(JPEG), 서버 응답(JSON, 위험 판단 decision 포함), 그 프레임의 DA3 깊이 맵을 저장한다.

앱에서 [시연 시작]을 누르면 [시연 종료]까지 이 서버(8001번 포트)로 보낸다. 그 밖에는 평소 서버(8000번)로 간다.
시연 이름은 앱에서 시작 전에 입력하고, 폴더 이름에 들어간다.
app_server 코드는 수정하지 않는다. 깊이 맵은 이 스크립트가 파이프라인의 depth.run 결과를 옆에서 받아 저장한다
(서버가 앱에 보내는 결과와 똑같은 깊이 맵).

    cd depth/test
    DEPTH_EVERY_N=1 python record_server.py          # 켜 두고 앱에서 시연을 여러 번 하면 된다

저장 구조 (recordings/<날짜>/)
    시연목록.csv                       시연마다 한 줄: 번호, 이름, 시작·끝, 길이, 프레임 수, 경고 프레임 수, 해상도, 폴더
    03_정지_4m_143512/                 <번호>_<시연 이름>_<시작 시각>
        frames/000123.jpg              앱이 보낸 JPEG 그대로
        depth/000123.npy               DA3 깊이 맵 (미터, float16, 모델 출력 해상도)
        results.jsonl                  한 줄에 프레임 하나: frame_id, captured_at_ms, server_recv_ms, response, depth_map
                                       response.decision = 그 프레임의 위험 판단 (decision_logic 결과 그대로)
        meta.json                      시연 정보, 파이프라인 설정, 환경 변수

시연 도중 연결이 잠깐 끊겼다 다시 붙어도 앱이 같은 시연 ID를 보내므로 같은 폴더에 이어서 저장한다.
evaluate.py는 마커 영역의 정답 Z와 이 깊이 맵의 같은 점 값을 비교한다.
DEPTH_EVERY_N=1로 기록할 것 (모든 프레임에 깊이 맵). 1보다 크면 깊이 맵 없는 프레임은 비교에서 빠진다.
깊이 맵은 1장에 약 0.3MB (Low 기준 280x504 float16), 15fps로 1분이면 약 250MB.
"""
import argparse
import asyncio
import csv
import json
import logging
import os
import re
import sys
import threading
import time
import uuid
from contextlib import asynccontextmanager
from pathlib import Path

HERE = Path(__file__).resolve().parent
APP_SERVER = HERE.parent.parent / "app_server"
sys.path.insert(0, str(APP_SERVER))

import numpy as np  # noqa: E402
from fastapi import FastAPI, WebSocket  # noqa: E402

import server as base  # noqa: E402  (handle_frame, HEADER, MAX_QUEUE 재사용)
from decision import build_decider  # noqa: E402
from demo_video import make_videos  # noqa: E402
from pipeline import build_pipeline  # noqa: E402

log = logging.getLogger("record")

INDEX_NAME = "시연목록.csv"
# 시연 연결이 끊기고 이 시간(초) 안에 다시 붙지 않으면 시연이 끝난 것으로 보고 영상을 만든다
VIDEO_DELAY_S = 5.0


class DepthTap:
    """파이프라인의 depth.run을 감싸서, 그 프레임에서 계산한 깊이 맵을 기록용으로 받아 둔다.
    app_server 코드는 그대로 두고 이 프로세스 안의 객체에만 적용한다."""

    def __init__(self, pipeline):
        self._local = threading.local()
        self.enabled = getattr(pipeline, "depth", None) is not None
        if self.enabled:
            run = pipeline.depth.run

            def tapped(rgb):
                d = run(rgb)
                self._local.last = d
                return d

            pipeline.depth.run = tapped

    def clear(self):
        self._local.last = None

    def take(self):
        d = getattr(self._local, "last", None)
        self._local.last = None
        return d


def safe_name(name: str) -> str:
    """폴더 이름에 쓸 수 있게: 공백 → _, 경로·특수 문자 제거"""
    s = re.sub(r"\s+", "_", name.strip())
    s = re.sub(r'[\\/:*?"<>|.\x00-\x1f]', "", s)
    return s[:40] or "시연"


class Demo:
    """시연 하나 = 폴더 하나. 연결이 끊겼다 다시 붙으면 같은 객체로 이어서 저장한다."""

    def __init__(self, day_dir: Path, index: int, demo_id: str, name: str, meta_base: dict):
        self.index, self.demo_id, self.name = index, demo_id, name
        self.started = time.time()
        self.folder = f"{index:02d}_{safe_name(name)}_{time.strftime('%H%M%S', time.localtime(self.started))}"
        self.day_dir = day_dir
        self.dir = day_dir / self.folder
        (self.dir / "frames").mkdir(parents=True, exist_ok=True)
        (self.dir / "depth").mkdir(parents=True, exist_ok=True)
        self.meta_base = meta_base
        self.frames = self.depth_maps = self.warn_frames = 0
        self.connections = 0
        self.resolutions = set()
        self.last_frame = None
        self._f = None
        self._video_timer = None
        self._video_lock = threading.Lock()

    @property
    def rel(self):
        return f"{self.day_dir.name}/{self.folder}"

    def open(self):
        if self._video_timer is not None:  # 잠깐 끊겼다 다시 붙음: 영상은 시연이 진짜 끝난 뒤에 만든다
            self._video_timer.cancel()
            self._video_timer = None
        self.connections += 1
        self._f = open(self.dir / "results.jsonl", "a", encoding="utf-8")

    def save(self, data: bytes, recv_wall_ms: float, response_text: str, depth_map=None):
        version, orient, frame_id, captured_at_ms, w, h, length = base.HEADER.unpack_from(data)
        jpeg = data[base.HEADER.size: base.HEADER.size + length]
        (self.dir / "frames" / f"{frame_id:06d}.jpg").write_bytes(jpeg)
        depth_rel = None
        if depth_map is not None:
            depth_rel = f"depth/{frame_id:06d}.npy"
            np.save(self.dir / depth_rel, np.asarray(depth_map, dtype=np.float16))
            self.depth_maps += 1
        response = json.loads(response_text)
        command = (response.get("decision") or {}).get("command") or {}
        if command.get("level") in ("normal", "urgent"):
            self.warn_frames += 1
        row = {
            "frame_id": frame_id,
            "captured_at_ms": captured_at_ms,  # 폰 시계
            "server_recv_ms": round(recv_wall_ms, 1),  # 서버 시계 (두 시계는 맞춰져 있지 않을 수 있음)
            "width": w,
            "height": h,
            "response": response,
            "depth_map": depth_rel,  # 이 프레임의 DA3 깊이 맵 (없으면 null)
        }
        self._f.write(json.dumps(row, ensure_ascii=False) + "\n")
        self.frames += 1
        self.resolutions.add(f"{w}x{h}")
        self.last_frame = time.time()
        if self.frames % 100 == 0:
            self._f.flush()
            print(f"  [{self.folder}] {self.frames}장", flush=True)

    def meta(self):
        end = self.last_frame or self.started
        return {
            **self.meta_base,
            "index": self.index,
            "name": self.name,
            "demo_id": self.demo_id,
            "folder": self.folder,
            "started_at": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(self.started)),
            "ended_at": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(end)),
            "seconds": round(end - self.started, 1),
            "frames": self.frames,
            "depth_maps": self.depth_maps,
            "warn_frames": self.warn_frames,
            "resolutions": sorted(self.resolutions),
            "connections": self.connections,
        }

    def close(self):
        """연결이 끊길 때마다: 파일을 닫고 meta.json과 시연목록.csv를 새로 쓴다."""
        if self._f:
            self._f.close()
        self._f = None
        (self.dir / "meta.json").write_text(json.dumps(self.meta(), ensure_ascii=False, indent=2), encoding="utf-8")
        write_index(self.day_dir)

    def schedule_video(self, delay_s):
        """연결이 끝나고 delay_s 동안 다시 붙지 않으면 시연이 끝난 것으로 보고 영상을 만든다 (별도 스레드, 응답에 영향 없음)."""
        if self._video_timer is not None:
            self._video_timer.cancel()
        self._video_timer = threading.Timer(delay_s, self._make_video)
        self._video_timer.start()

    def _make_video(self):
        with self._video_lock:
            try:
                make_videos(self.dir, log=lambda s: print(s, flush=True))
            except Exception as e:
                log.error("시연 영상을 만들지 못했습니다 (%s): %s: %s  → python demo_video.py %s 로 다시 만들 수 있습니다",
                          self.rel, type(e).__name__, e, self.rel)


def write_index(day_dir: Path):
    """날짜 폴더의 시연목록.csv를 각 시연의 meta.json으로 다시 만든다 (엑셀에서 열리게 utf-8-sig)."""
    rows = []
    for m in sorted(day_dir.glob("*/meta.json")):
        try:
            rows.append(json.loads(m.read_text(encoding="utf-8")))
        except Exception:
            continue
    rows.sort(key=lambda r: r.get("index", 0))
    keys = [("index", "번호"), ("name", "이름"), ("started_at", "시작"), ("ended_at", "끝"), ("seconds", "길이(초)"),
            ("frames", "프레임"), ("depth_maps", "깊이 맵"), ("warn_frames", "경고 프레임"), ("resolutions", "해상도"),
            ("connections", "연결 횟수"), ("folder", "폴더")]
    with open(day_dir / INDEX_NAME, "w", newline="", encoding="utf-8-sig") as f:
        w = csv.writer(f)
        w.writerow([k[1] for k in keys])
        for r in rows:
            w.writerow([" ".join(r[k]) if k == "resolutions" else r.get(k) for k, _ in keys])


class DemoStore:
    def __init__(self, root: Path, meta_base: dict):
        self.root = root
        self.meta_base = meta_base
        self.demos = {}  # demo_id → Demo

    def get(self, demo_id: str, name: str):
        """(시연, 이어서 저장인지)"""
        if demo_id in self.demos:
            return self.demos[demo_id], True
        day_dir = self.root / time.strftime("%Y-%m-%d")
        day_dir.mkdir(parents=True, exist_ok=True)
        used = [int(p.name[:2]) for p in day_dir.iterdir() if p.is_dir() and p.name[:2].isdigit()]
        demo = Demo(day_dir, max(used, default=0) + 1, demo_id, name, self.meta_base)
        self.demos[demo_id] = demo
        return demo, False


def make_app(root: Path, video_delay_s=VIDEO_DELAY_S):
    """video_delay_s: 시연 연결이 끝나고 이만큼 다시 붙지 않으면 영상을 만든다 (None이면 만들지 않음)"""

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.pipeline = build_pipeline()
        app.state.tap = DepthTap(app.state.pipeline)
        app.state.decider = build_decider()
        if not app.state.tap.enabled:
            log.warning("거리 추정이 꺼져 있어 깊이 맵을 저장하지 않습니다 (evaluate.py에서 DA3 비교 불가)")
        every_n = getattr(app.state.pipeline, "depth_every_n", 1)
        if every_n != 1:
            log.warning("DEPTH_EVERY_N=%d: 깊이 맵이 %d프레임에 한 번만 저장됩니다. 평가용으로는 1을 권장", every_n, every_n)
        meta_base = {
            "pipeline": app.state.pipeline.info(),
            "depth_maps_saved": app.state.tap.enabled,
            "decision": app.state.decider.info() if app.state.decider else {"enabled": False},
            "env": {k: v for k, v in os.environ.items() if k.startswith(("YOLO_", "DEPTH_", "DA3_", "PIPELINE_"))},
        }
        app.state.store = DemoStore(root, meta_base)
        print(f"[시연 기록 서버] 준비 완료. 저장 위치: {root}/<날짜>/  — 앱에서 [시연 시작]을 누르세요.", flush=True)
        yield
        print(f"[시연 기록 서버] 종료. 이번에 기록한 시연 {len(app.state.store.demos)}개", flush=True)

    app = FastAPI(lifespan=lifespan)

    @app.get("/health")
    def health():
        demos = [d.meta() for d in app.state.store.demos.values()]
        decider = app.state.decider
        return {"ok": True, "mode": "record", "root": str(root),
                "demos": [{k: m[k] for k in ("index", "name", "folder", "frames", "seconds")} for m in demos],
                "pipeline": app.state.pipeline.info(),
                "decision": decider.info() if decider else {"enabled": False}}

    def run_frame(pipeline, tap, decider, data, t_recv):
        """서버와 같은 처리(위험 판단 포함) + 그 프레임에서 계산한 깊이 맵 (같은 스레드에서 받아야 다른 프레임과 섞이지 않는다)"""
        tap.clear()
        text = base.handle_frame(pipeline, data, t_recv, decider)
        return text, tap.take()

    async def worker(ws: WebSocket, pipeline, demo: Demo, queue: asyncio.Queue):
        tap = ws.app.state.tap
        while True:
            item = await queue.get()
            if item is None:  # 연결 종료: 남은 프레임까지 처리·저장한 뒤 끝낸다
                return
            t_recv, wall_ms, data = item
            try:
                text, depth_map = await asyncio.to_thread(run_frame, pipeline, tap, ws.app.state.decider, data, t_recv)
            except base.ProtocolError as e:
                log.warning("프로토콜 오류, 연결을 닫습니다: %s", e)
                await ws.close(code=1003)
                return
            try:
                await ws.send_text(text)  # 앱 응답을 먼저 보내고 저장은 그 뒤에 (지연에 영향 없게)
            except Exception:  # 연결이 이미 끊겼어도 기록은 남긴다
                pass
            await asyncio.to_thread(demo.save, data, wall_ms, text, depth_map)

    @app.websocket("/ws")
    async def ws_endpoint(ws: WebSocket):
        await ws.accept()
        demo_id = ws.query_params.get("demo") or uuid.uuid4().hex[:8]
        name = ws.query_params.get("name") or "이름없음"
        demo, resumed = ws.app.state.store.get(demo_id, name)
        demo.open()
        if resumed:
            print(f"▶ 시연 {demo.index:02d} 이어서 기록 (연결 {demo.connections}번째): {demo.rel}", flush=True)
        else:
            print(f"▶ 시연 {demo.index:02d} 기록 시작: {demo.rel}", flush=True)
        try:  # 앱에 저장 폴더를 알려 준다 (앱 화면 "서버 저장 폴더")
            await ws.send_text(json.dumps({"type": "demo", "demo": demo_id, "folder": demo.rel, "resumed": resumed},
                                          ensure_ascii=False))
        except Exception:
            pass

        pipeline = ws.app.state.pipeline
        pipeline.reset()
        if ws.app.state.decider is not None:
            ws.app.state.decider.reset()
        queue: asyncio.Queue = asyncio.Queue()
        task = asyncio.create_task(worker(ws, pipeline, demo, queue))
        try:
            while not task.done():
                msg = await ws.receive()
                if msg["type"] == "websocket.disconnect":
                    break
                data = msg.get("bytes")
                if data is None:
                    continue
                if queue.qsize() >= base.MAX_QUEUE:
                    queue.get_nowait()
                queue.put_nowait((time.perf_counter(), time.time() * 1000, data))
        finally:
            if not task.done():
                queue.put_nowait(None)
                try:
                    await asyncio.wait_for(task, timeout=30)
                except Exception:
                    task.cancel()
            demo.close()
            m = demo.meta()
            print(f"■ 시연 {demo.index:02d} 연결 끝: {m['frames']}장, 깊이 맵 {m['depth_maps']}장, "
                  f"경고 {m['warn_frames']}장, {m['seconds']}초  → {demo.rel}", flush=True)
            if video_delay_s is not None:
                demo.schedule_video(video_delay_s)

    return app


def main():
    ap = argparse.ArgumentParser(description="시연 기록 서버 (앱 [시연 시작] ~ [시연 종료]를 시연 하나의 폴더로 저장)")
    ap.add_argument("--root", default=str(HERE / "recordings"), help="저장 위치 (아래에 날짜 폴더가 생긴다)")
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8001, help="앱 [시연 시작]이 보내는 포트 (평소 서버는 8000)")
    ap.add_argument("--no-video", action="store_true", help="시연 영상(stream.mp4, review.mp4)을 만들지 않는다")
    args = ap.parse_args()

    import uvicorn

    uvicorn.run(make_app(Path(args.root), None if args.no_video else VIDEO_DELAY_S), host=args.host, port=args.port)


if __name__ == "__main__":
    main()
