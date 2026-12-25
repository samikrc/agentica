# Audio Transcription

Agentica transcribes local audio/video files and YouTube URLs through a local
`whisper-cli` executable and `ffmpeg`. No JNI or native library binding is
required.

## Components

- **whisper-cli** — whisper.cpp command-line transcription binary.
- **ffmpeg** — decodes input audio/video to a temporary 16 kHz mono WAV.
- **Whisper model** — GGML model, default `ggml-large-v3-turbo.bin`.
- **yt-dlp** — only needed for YouTube URL transcription.

All managed downloads live under Agentica's runtime data directory:

- Windows: `%APPDATA%\Agentica\tools` and `...\models`
- macOS: `~/Library/Application Support/Agentica/tools` and `.../models`
- Linux/WSL: `~/.local/share/Agentica/tools` and `.../models`

`AGENTICA_DATA_DIR` overrides the base directory.

## Automatic setup and approval

The first time an audio or YouTube tool is called, Agentica checks for existing
software before downloading anything:

1. explicit path in Settings → Audio;
2. Agentica-managed tools directory;
3. `PATH`;
4. common platform paths:
   - macOS: `/opt/homebrew/bin`, `/usr/local/bin`, `/opt/local/bin`, `/usr/bin`, `~/.local/bin`;
   - Windows: WinGet links, Scoop shims, Chocolatey bin, common FFmpeg folders, `System32` for `nvidia-smi`.

If something is missing, an **Audio Setup** modal shows the exact components,
sizes, sources, destination, and selected GPU variant. No bytes are downloaded
until you approve. Progress is shown per component; completed components are
kept if you cancel.

Settings → Audio provides the same status and setup controls for manual setup.
Leave path fields empty for auto-detection/managed downloads, or enter explicit
paths.

## Windows 11

### FFmpeg

Install a full FFmpeg build (recommended for future video-search hardware
acceleration):

```powershell
winget install ffmpeg
```

or download a full build from https://www.gyan.dev/ffmpeg/builds/ or
https://github.com/BtbN/FFmpeg-Builds. The standard essentials build is enough
for audio decoding; the full build also includes hardware video acceleration.

### whisper-cli with CUDA

Agentica can download a pinned whisper.cpp Windows branch-build archive. The
archive bundles the CUDA runtime/cuBLAS DLLs, so only an NVIDIA driver is needed
at runtime — no CUDA Toolkit installation is required.

Variant selection uses `nvidia-smi`:

```powershell
nvidia-smi --query-gpu=name,driver_version,compute_cap --format=csv,noheader,nounits
```

- compute capability 5.0–9.0 and driver supporting CUDA ≥ 12.4 → CUDA 12.4 x64
- driver supporting CUDA 11.8–12.3 → CUDA 11.8 x64
- no NVIDIA GPU / no `nvidia-smi` → CPU x64
- Blackwell / RTX 50-series (compute 10.0/12.0) → CPU, or build from source with CUDA 12.8+

Override the automatic choice with **Settings → Audio → Windows Whisper variant**
(`auto`, `cpu`, `cuda118`, `cuda124`).

### Building whisper-cli yourself

If you prefer a local build:

1. Install Visual Studio 2022 C++ build tools, CMake, and the NVIDIA CUDA Toolkit.
2. Clone `https://github.com/ggml-org/whisper.cpp` and check out `v1.9.6`.
3. Configure and build:

```powershell
cmake -B build -A x64 -DGGML_CUDA=ON -DCMAKE_BUILD_TYPE=Release
cmake --build build --config Release
```

4. Set **Settings → Audio → Whisper CLI executable** to the resulting
   `whisper-cli.exe`.

## macOS

Homebrew is the easiest path:

```bash
brew install whisper.cpp ffmpeg
```

`whisper.cpp` provides a Metal-enabled `whisper-cli`; `ffmpeg` includes
VideoToolbox support. Agentica detects these in `/opt/homebrew/bin` or
`/usr/local/bin`. If they are missing, the setup modal shows copyable commands
and a **Recheck** action.

To build whisper.cpp from source:

```bash
brew install cmake ffmpeg pkg-config
git clone https://github.com/ggml-org/whisper.cpp
cd whisper.cpp
git checkout v1.9.6
cmake -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build -j --config Release
```

Then set the path to `build/bin/whisper-cli`.

## Models

Default model: `large-v3-turbo` (full, ~1.62 GB, recommended). Smaller quantized
and compact multilingual models are selectable in Settings → Audio. Agentica downloads models from
Hugging Face with pinned sizes and SHA-256 verification.

For Hinglish/Hindi transcription, use a multilingual model (not an `.en`
model). A custom local model path can be configured with **Model path override**.

## yt-dlp

`yt-dlp` is auto-detected from Settings, managed tools, `PATH`, and common
locations. If absent, Agentica can lazy-download the pinned official binary for
Windows, macOS, or Linux after approval.

## Tool usage

### Local audio/video

```text
docs_transcribe_audio path=audio/interview.mp3 language=en
docs_transcribe_audio path=audio/interview.mp3 language=hi translate=true cleanup=true
```

Arguments:

- `path` — workspace-relative audio/video file.
- `language` — Whisper language code or `auto` (default).
- `translate` — pass `-tr` to translate to English.
- `cleanup` — optional LLM cleanup/translation pass.
- `timestamps` — include `[mm:ss]` timestamps in formatted output.

The local pipeline decodes with `ffmpeg` to a temporary 16 kHz mono WAV, then runs
`whisper-cli` with JSON output (`-oj -of <prefix> -pp`), a thread count computed
as 60% of available CPUs, and fixed `-mc 0` to avoid repeated text toward the end
of long audio.

### YouTube

```text
media_transcribe_youtube url="https://www.youtube.com/watch?v=..." language=en
media_transcribe_youtube url="https://www.youtube.com/watch?v=..." language=hi translate=true cleanup=true
```

Only allowlisted YouTube hosts are accepted. The audio is downloaded to a
temporary directory, transcribed, and the temporary files are removed. YouTube
transcripts are marked as untrusted web content.

## Hinglish

The caller should choose the language mode explicitly (or ask the user):

- **English video:** `language=en`, `translate=false`
- **Hinglish video:** `language=hi`, `translate=true`

`translate=true` runs `whisper-cli -tr`, which translates to English. For the
most reliable full-English output, also set `cleanup=true`: the optional LLM
pass translates any residual Hindi/Hinglish and cleans punctuation/paragraphs
without summarizing or adding facts.

`cleanup=true` sends the transcript to the configured LLM provider; token usage
is recorded through the normal token-accounting path.

## Audio limits

Audio inputs are capped at **180 minutes** (3 hours). The limit is hardcoded in
`AudioLimits.MaxDurationMinutes`; local files are checked with `ffprobe`/`ffmpeg`
before decoding, and YouTube videos are checked with `yt-dlp` metadata before
download. Longer inputs fail with `audio_too_long` rather than being truncated.
Process timeouts scale with detected duration.

Optional LLM cleanup is capped at **200,000 transcript characters**
(`AudioLimits.MaxCleanupChars`). Longer transcripts are returned raw with a
warning instead of making an unbounded number of LLM calls. Cleanup chunks are
3,000 characters and check cancellation between chunks.

## Updating pinned artifacts

All managed tool and model versions, URLs, sizes, and SHA-256 values live in:

```text
backend/src/main/resources/audio/artifacts.json
```

Update that manifest when upgrading `whisper-cli`, FFmpeg, `yt-dlp`, or a Whisper
model. Keep the size and SHA-256 values pinned and verify them after downloading
the new release. No Scala source changes are required for a version bump.

## Troubleshooting

- **Missing executable** — run `deps_check` or open Settings → Audio and click
  **Recheck**; enter an explicit path if the tool is installed elsewhere.
- **GPU not used** — check that your `whisper-cli` build includes CUDA/Metal,
  and that **Allow GPU acceleration** is enabled.
- **Model not found** — download the selected model or set **Model path override**.
- **YouTube download fails** — update `yt-dlp`, check network access, and only
  process content you have rights to; private/members-only videos may require
  sign-in and are outside this feature's scope.
- **Hinglish still contains Hindi** — try `cleanup=true`, or use a larger
  multilingual model.

## Security and rights

- External processes run through `ProcessBuilder` without a shell.
- Downloads use pinned URLs and SHA-256 checksums; archives are extracted with
  path-traversal protection.
- Local paths are sandboxed to the session workspace.
- Only public YouTube content is supported; no DRM or private-video bypass.
  Users are responsible for complying with YouTube's Terms of Service and
  applicable copyright law.
