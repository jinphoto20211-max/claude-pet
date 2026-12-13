import asyncio
import io
import os
import random
import subprocess
import numpy as np
import onnxruntime as ort
import torch
import torch.nn as nn
from scipy.io import wavfile
from scipy.signal import resample_poly
import edge_tts

VOICES = [
    "ko-KR-SunHiNeural",
    "ko-KR-InJoonNeural",
    "ko-KR-HyunsuNeural",
    "ko-KR-BongJinNeural",
    "ko-KR-GookMinNeural",
    "ko-KR-JiMinNeural",
    "ko-KR-SeoHyeonNeural",
    "ko-KR-SoonBokNeural",
    "ko-KR-YuJinNeural",
]

POS_TEXTS = ["로디야", "로디야!", "로디야?", "로디야~"]
NEG_TEXTS = [
    "로디", "로디가", "로디는", "로디랑", "로디한테",
    "어디야", "뭐야", "아니야", "오디야", "코디야", "야",
    "하진아", "여보", "엄마", "자비스", "알렉사", "빅스비", "클로드",
    "유튜브 켜줘", "오늘 날씨 어때", "몇 시야", "네 알겠어요",
    "이거 해줘", "잠깐만", "안녕하세요", "고마워", "진짜?",
    "핸드폰", "거실", "퇴근", "내일 일정 알려줘",
]
RATES = ["-15%", "-5%", "+0%", "+10%", "+20%"]
PITCHES = ["-8Hz", "+0Hz", "+8Hz"]

SR = 16000
CHUNK = 1280


async def synth_to_16k(text: str, voice: str, rate: str, pitch: str) -> np.ndarray:
    comm = edge_tts.Communicate(text, voice, rate=rate, pitch=pitch)
    mp3_bytes = bytearray()
    async for msg in comm.stream():
        if msg["type"] == "audio":
            mp3_bytes.extend(msg["data"])
    proc = subprocess.run(
        ["ffmpeg", "-y", "-i", "pipe:0", "-ar", str(SR), "-ac", "1", "-f", "s16le", "pipe:1"],
        input=bytes(mp3_bytes),
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        check=True,
    )
    pcm = np.frombuffer(proc.stdout, dtype=np.int16).astype(np.float32) / 32768.0
    # Trim leading/trailing near-silence
    nz = np.where(np.abs(pcm) > 0.01)[0]
    if len(nz) > 0:
        pcm = pcm[max(0, nz[0] - 800) : min(len(pcm), nz[-1] + 800)]
    return pcm


async def generate_clips():
    pos_clips, neg_clips = [], []
    sem = asyncio.Semaphore(8)

    async def gen_pos(v, t, r, p):
        async with sem:
            try:
                pos_clips.append(await synth_to_16k(t, v, r, p))
            except Exception:
                pass

    async def gen_neg(v, t, r):
        async with sem:
            try:
                neg_clips.append(await synth_to_16k(t, v, r, "+0Hz"))
            except Exception:
                pass

    tasks = []
    for v in VOICES:
        for t in POS_TEXTS:
            for r in RATES:
                for p in PITCHES:
                    if random.random() < 0.65:
                        tasks.append(gen_pos(v, t, r, p))
        for t in NEG_TEXTS:
            tasks.append(gen_neg(v, t, random.choice(["-10%", "+0%", "+10%"])))
    await asyncio.gather(*tasks)
    print(f"Generated {len(pos_clips)} positive clips, {len(neg_clips)} negative clips")
    return pos_clips, neg_clips


def make_noise(length: int, level: float) -> np.ndarray:
    return (np.random.randn(length).astype(np.float32) * level)


def embed_clip(audio_2s: np.ndarray, mel_sess, emb_sess) -> np.ndarray:
    # audio_2s: length >= 25600 (20 chunks of 1280 -> produces ~100 mel frames -> ~4 embedding windows)
    mel_buf = []
    emb_hist = [np.zeros(96, dtype=np.float32) for _ in range(16)]
    mel_in = mel_sess.get_inputs()[0].name
    emb_in = emb_sess.get_inputs()[0].name

    for i in range(len(audio_2s) // CHUNK):
        chunk = audio_2s[i * CHUNK : (i + 1) * CHUNK][None, :]
        mel_out = mel_sess.run(None, {mel_in: chunk})[0]
        mel_out = mel_out / 10.0 + 2.0
        for j in range(5):
            mel_buf.append(mel_out[j * 32 : (j + 1) * 32] if mel_out.ndim == 1 else mel_out.reshape(-1)[j * 32 : (j + 1) * 32])
        while len(mel_buf) >= 76:
            window = np.stack(mel_buf[:76], axis=0).astype(np.float32)[None, :, :, None]
            emb = emb_sess.run(None, {emb_in: window})[0].reshape(96)
            emb_hist.pop(0)
            emb_hist.append(emb)
            mel_buf = mel_buf[8:]
    return np.stack(emb_hist, axis=0).astype(np.float32)  # (16, 96)


def build_dataset(pos_clips, neg_clips, mel_sess, emb_sess):
    X, y = [], []
    win_len = 28 * CHUNK  # ~2.24s

    for clip in pos_clips:
        for _ in range(3):
            gain = random.uniform(0.25, 1.1)
            noise_lvl = random.uniform(0.001, 0.015)
            bg = make_noise(win_len, noise_lvl)
            c = clip * gain
            if len(c) < win_len - CHUNK:
                # Place near the end so the 16-frame embedding window captures the full phrase
                end_pos = win_len - random.randint(0, 4 * CHUNK)
                start_pos = max(0, end_pos - len(c))
                bg[start_pos : start_pos + len(c[: end_pos - start_pos])] += c[: end_pos - start_pos]
            else:
                bg += c[-win_len:]
            X.append(embed_clip(bg, mel_sess, emb_sess))
            y.append(1.0)

    for clip in neg_clips:
        for _ in range(2):
            gain = random.uniform(0.2, 1.1)
            bg = make_noise(win_len, random.uniform(0.001, 0.015))
            c = clip * gain
            if len(c) < win_len:
                start_pos = random.randint(0, win_len - len(c))
                bg[start_pos : start_pos + len(c)] += c
            else:
                start = random.randint(0, len(c) - win_len)
                bg += c[start : start + win_len]
            X.append(embed_clip(bg, mel_sess, emb_sess))
            y.append(0.0)

    # Explicit silence / pure noise negatives (critical!)
    for _ in range(150):
        bg = make_noise(win_len, random.choice([0.0, 0.0005, 0.002, 0.01, 0.03]))
        X.append(embed_clip(bg, mel_sess, emb_sess))
        y.append(0.0)

    X = np.stack(X, axis=0)
    y = np.array(y, dtype=np.float32)
    idx = np.random.permutation(len(X))
    return X[idx], y[idx]


class WakeClassifier(nn.Module):
    def __init__(self):
        super().__init__()
        self.net = nn.Sequential(
            nn.Flatten(),
            nn.Linear(16 * 96, 128),
            nn.LayerNorm(128),
            nn.ReLU(),
            nn.Dropout(0.25),
            nn.Linear(128, 64),
            nn.ReLU(),
            nn.Linear(64, 1),
            nn.Sigmoid(),
        )

    def forward(self, x):
        return self.net(x)


async def main():
    assets = "app/src/main/assets"
    mel_sess = ort.InferenceSession(f"{assets}/melspectrogram.onnx", providers=["CPUExecutionProvider"])
    emb_sess = ort.InferenceSession(f"{assets}/embedding_model.onnx", providers=["CPUExecutionProvider"])

    pos_clips, neg_clips = await generate_clips()
    X, y = build_dataset(pos_clips, neg_clips, mel_sess, emb_sess)
    print(f"Dataset shape: {X.shape}, pos={int(y.sum())}, neg={int(len(y) - y.sum())}")

    split = int(len(X) * 0.85)
    X_tr, y_tr = torch.from_numpy(X[:split]), torch.from_numpy(y[:split]).unsqueeze(1)
    X_va, y_va = torch.from_numpy(X[split:]), torch.from_numpy(y[split:]).unsqueeze(1)

    model = WakeClassifier()
    opt = torch.optim.AdamW(model.parameters(), lr=1e-3, weight_decay=1e-3)
    loss_fn = nn.BCELoss()

    for epoch in range(1, 36):
        model.train()
        perm = torch.randperm(len(X_tr))
        for i in range(0, len(X_tr), 64):
            b = perm[i : i + 64]
            opt.zero_grad()
            out = model(X_tr[b])
            loss = loss_fn(out, y_tr[b])
            loss.backward()
            opt.step()
        if epoch % 5 == 0 or epoch == 35:
            model.eval()
            with torch.no_grad():
                p = model(X_va)
                acc = ((p > 0.5).float() == y_va).float().mean().item()
                pos_mean = p[y_va == 1].mean().item()
                neg_mean = p[y_va == 0].mean().item()
                print(f"Epoch {epoch:2d} | val_acc={acc:.4f} | pos_mean={pos_mean:.3f} | neg_mean={neg_mean:.3f}")

    model.eval()
    out_onnx = f"{assets}/rody_ya_v0.1.onnx"
    dummy = torch.zeros(1, 16, 96, dtype=torch.float32)
    torch.onnx.export(
        model,
        dummy,
        out_onnx,
        input_names=["input"],
        output_names=["output"],
        opset_version=13,
        dynamo=False,
    )
    print(f"Saved {out_onnx} ({os.path.getsize(out_onnx)} bytes)")


if __name__ == "__main__":
    asyncio.run(main())
# trigger training
