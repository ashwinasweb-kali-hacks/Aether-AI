# Aether AI — measured benchmarks

All numbers below were produced by the app itself on the target device. Nothing
is estimated or copied from another machine. The Models screen keeps the last
run in `benchmark_last`; the chat header shows live tokens/second.

Device: Realme GT 6T (RMX3853), Snapdragon 7+ Gen 3, Adreno 732, 8 GB RAM,
Android 16 (SDK 36).

Model: `qwen3-vl-4b-heretic-Q4_K_M.gguf` (2.49 GB) + `mmproj-Qwen3VL-4B-Q8_0.gguf`
(454 MB), context 4096, CPU backend (no Vulkan), 6 threads.

## Observed (2026-12-13)

| Run | Prompt tokens | Prefill | Output tokens | Decode |
| --- | --- | --- | --- | --- |
| greeting turn | 94 | 4955 ms | 41 | 9.0 tok/s |
| follow-up | 146 | 3911 ms | 41 | 8.2 tok/s |
| follow-up | 242 | 8318 ms | 47 | 8.4 tok/s |
| photosynthesis | 312 | 11439 ms | 174 | 7.9 tok/s |

- Warm prefill ≈ 27 tok/s (derived from the table; the first turn pays extra
  graph/allocation cost).
- **Model load: ≈ 40 s** from app start to "Engine ready" (2.49 GB weights +
  vision projector, mmap-backed).
- Memory retrieval ran on every turn after the first (`1–2 memories used` in the
  composer), and memory extraction wrote new rows (visible on the Memory screen).

## Reading these numbers honestly

- Decode speed is CPU-bound on a 4B Q4_K_M model. Long replies at ~8 tok/s are
  expected; this is not a GPU result.
- Prefill dominates the first token. Prompt size grows with history + retrieved
  memories, so late-conversation turns have a longer wait before streaming.
- A Vulkan backend may improve matrix throughput, but it is not in this build.
  Enable it only if a measured A/B on this device shows a win.
