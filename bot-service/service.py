"""HTTP adapter for the unchanged Manhwa Cleaner Pro v4 processing pipeline."""
import asyncio
import concurrent.futures
import os
import tempfile
from pathlib import Path
from contextlib import asynccontextmanager
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import FileResponse
from starlette.background import BackgroundTask
import torch
# Force the original LaMa loader to deserialize CUDA-authored weights on CPU.
_original_jit_load = torch.jit.load
def _cpu_jit_load(*args, **kwargs):
    kwargs['map_location'] = 'cpu'
    return _original_jit_load(*args, **kwargs)
torch.jit.load = _cpu_jit_load
import bot_fixed as bot
import numpy as np
_original_detect = bot.detect_text
def _detect_with_ocr_fallback(rgb):
    boxes = _original_detect(rgb)
    if boxes:
        return boxes
    # PaddleOCR wrapper fallback only when the original detector returns no boxes.
    result = bot._OCR.ocr(np.ascontiguousarray(rgb[:, :, ::-1]), det=True, rec=False, cls=False)
    return [p for item in (result or []) if (p := bot._extract_points(item)) is not None]
bot.detect_text = _detect_with_ocr_fallback

LANGS={"en","korean","japan","ch","ar"}
MAX_BYTES=32*1024*1024
pool=None
def init():
    bot.init_worker(int(os.getenv("THREADS_PER_WORKER","2")), os.getenv("OCR_LANG","korean"))
@asynccontextmanager
async def lifespan(app):
    global pool
    pool=concurrent.futures.ProcessPoolExecutor(max_workers=1,initializer=init)
    await asyncio.get_running_loop().run_in_executor(pool,bot.ping)
    try: yield
    finally: pool.shutdown(wait=True,cancel_futures=True)
app=FastAPI(lifespan=lifespan)
@app.get("/health")
async def health():
    try: ready=await asyncio.get_running_loop().run_in_executor(pool,bot.ping)
    except Exception as e: raise HTTPException(503,str(e))
    return {"ready":ready,"engine":"bot_fixed.py v4"}
@app.post("/clean")
async def clean(request:Request,lang:str="korean",sfx:int=0):
    if lang not in LANGS or sfx not in (0,1): raise HTTPException(400,"Unsupported options")
    if lang != os.getenv("OCR_LANG","korean"): raise HTTPException(400,"OCR language differs from worker configuration")
    body=bytearray()
    async for chunk in request.stream():
        body.extend(chunk)
        if len(body)>MAX_BYTES: raise HTTPException(413,"Image too large")
    if not body: raise HTTPException(400,"Empty image")
    tmp=tempfile.TemporaryDirectory()
    folder=Path(tmp.name); inp=folder/"input.png"; output=folder/"output.png"
    inp.write_bytes(body)
    try:
        info=await asyncio.get_running_loop().run_in_executor(pool,bot.process_image,str(inp),str(output),bool(sfx))
        if not output.is_file(): raise RuntimeError("No output")
    except Exception as e:
        tmp.cleanup()
        raise HTTPException(422,str(e))
    return FileResponse(output,media_type="image/png",headers={"X-Cleaner-Engine":"bot_fixed.py-v4","X-OCR-Language":lang},background=BackgroundTask(tmp.cleanup))
