# ADR 0028 — FastConformer Italian for offline speech

Status: accepted and implemented. The operator confirmed voice recognition acceptance on the
phone on 26 December 2026.

## Decision

Use the pinned NVIDIA FastConformer Italian CTC INT8 export as Compass's speech model.
Keep Sherpa-ONNX 2.0.1 and Silero VAD from [ADR 0023](0023-offline-voice-destination-search.md).
Use CPU greedy CTC with two threads and a 16 kHz mono waveform. Initialize the recognizer
only after successful capture, trim the end-of-speech silence and release the stream and
recognizer after each request. This lets the app release microphone and VAD resources
before loading the recognizer.

Keep the versioned download manager and validate every model file. Leave Whisper files
in place until the new files are installed, or until the user removes the old model.
The app ships no weights. Use explicit numeric context for civic numbers and numbered
roads. Preserve uncertain words. The search field displays the editable transcript and fetches suggestions.
The operator chooses the resulting place.
Keep the existing search bias and allow the same destination coverage as typed queries.

## Evidence and limits

The official Sherpa-ONNX 2.0.1 Linux x86-64 CPU build loaded the pinned export and decoded
Italian with the network namespace isolated. An exploratory comparison used the first
eight matched Italian dev WAVs up to 640,000 bytes, in archive order, from
[FLEURS revision 70bb2e8](https://huggingface.co/datasets/google/fleurs/tree/70bb2e84b976b7e960aa89f1c648e09c59f894dd/data/it_it).
The same WAVs were decoded in separate processes with two threads per request.
Word errors ignore case, accents and punctuation.

| Model | Word errors | Median load | Median decode | Maximum RSS |
| --- | ---: | ---: | ---: | ---: |
| FastConformer INT8 | 1 / 114 | 2.85 s | 0.65 s | 326 MiB |
| Whisper base INT8 | 20 / 114 | 1.98 s | 3.56 s | 394 MiB |

A separate batch of six synthetic addresses decoded faster with FastConformer but used
more peak RAM than Whisper. Both models made street or locality errors. These samples
cover compatibility and provide an exploratory comparison. Phone acceptance is recorded in the
status above, without ARM64 timing, battery or word-error figures; to measure them, use the
[device procedure](../voice.md).
See [attribution](../data-sources.md#offline-voice-models-and-runtime).
