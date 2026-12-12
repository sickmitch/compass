# On-device speech acceptance

Compass uses FastConformer Italian INT8 through Sherpa-ONNX `nemo_ctc` with
16 kHz mono audio and 80 features. The roughly 174 MB download contains the CTC graph,
tokens and Silero VAD. Files live in private, versioned storage outside Android backup.
The app checks sizes and SHA-256 and installs each complete file atomically.

After upgrading from Whisper, open the microphone and approve the new download.
A failed or cancelled download leaves the old files for rollback. The app removes those
files after the new model is verified. If space is tight, use `Rimuovi vecchio modello`
before retrying. This affects the voice models only. App data and user settings
remain available, as does typed search while the new model is downloading.

Say the type and full name of the street, then `civico` and the number, then the
municipality or hamlet. In that explicit civic context, Compass converts unambiguous
cardinals to digits. Road identifiers such as `Strada statale sedici` stay attached
to their road type. Street names such as `Via Primo Maggio` and `Via Quattro Novembre`
retain their original form. Check and edit the transcription before pressing `Usa testo`.
The app sends only the confirmed text through the existing search flow.

## Operator phone checks

Run these checks while stationary:

1. In destination search open the microphone, approve the approximately 174 MB model download,
   then `Parla` and grant microphone access. Wait for `Parla usando il microfono del telefono`
   before speaking. Say `Portami in Via Roma numero ventotto Verona`, pause, inspect/edit the
   transcript and choose `Usa testo`. Expect the existing result list and manual selection.
2. Save a favorite named `Lavoro`, then say `Portami al lavoro`. After `Usa testo`, expect that
   favorite's saved coordinates selected, without automatic navigation or a Places lookup.
   Test `Portami al parcheggio` if a parking location exists. With only `Lavoro Milano` and
   `Lavoro Verona`, expect a favorites choice. A partial single match still requires selection.
3. With a valid driving route, say `Cerca un distributore di metano`: expect the existing CNG
   planning controls. Without a valid route, expect an instruction to set one first, not a
   generic Places result masquerading as the CNG inventory. Test ordinary intermediate-stop
   voice search as well as origin/destination search.
4. Run the WAV benchmark in airplane mode after installing the model. Offline transcription
   requires only the local model files. The destination search screen still follows backend
   availability, so testing Places results requires a connected backend.
5. Pause for less than 1.2 s inside a phrase: recording should continue. Silence at the start
   should report no speech after about 8 s; speech beyond 20 s should ask for a shorter request.
   Check that the first/last words survive ordinary pauses. Try backgrounding while listening
   and while processing: capture must stop, no result may subsequently navigate/change the query.
6. Deny the microphone permission; typing must remain usable. Retry after allowing it in app
   settings. Test an incoming call and Bluetooth connection/disconnection during capture. The
   supported input is the **phone microphone**, including with a headset connected. An unavailable
   route or call must yield an interruption/error, not a silent successful result.
7. Cancel a model download and retry: verified complete files are reused, partial ones restarted.
   Delete via `Rimuovi modelli scaricati`: the next voice request must offer download again.
   Check the dialog and license viewer in both themes and with the keyboard visible.

## Reproducible CPU benchmark (optional device test)

This compares repeated native loads/decodes with the **same** audio instead of variable speech.
It does not replace microphone/VAD or recognition-quality checks. Prerequisites: an authorized
ADB device, the matching app/test APKs from the local build, model already installed through the
app, and a personal 0.1–20 second Italian WAV called `voice-benchmark.wav` in the repository root.
The WAV must be RIFF PCM16, mono, 16 kHz; do not commit it. No cloud transcription or provider API
is called. From the repository root (`adb` from Android Platform-Tools on PATH):

```bash
android/gradlew -p android :app:installDebug :app:assembleDebugAndroidTest
adb install -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell 'run-as org.compass.cng.debug sh -c "cat > files/voice-benchmark.wav"' < voice-benchmark.wav
adb shell am instrument -w \
  -e class org.compass.cng.voice.VoiceBenchmarkTest \
  -e voiceBenchmarkFile voice-benchmark.wav \
  org.compass.cng.debug.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s CompassVoiceBenchmark:I CompassVoice:I '*:S'
adb shell run-as org.compass.cng.debug rm files/voice-benchmark.wav
```

Expected: one instrumentation test passes, with three numbered runs producing `load_ms`,
`verify_ms`, `record_ms`, `audio_ms`, `inference_ms`, `loaded_pss_kb`, `inference_pss_kb` and `total_ms`.
For supplied WAVs, `record_ms` is only buffer preparation; actual microphone timing is measured
by the normal UI flow under `CompassVoice`. `verify_ms` measures file verification and `load_ms` measures native model construction. PSS is whole-process sampled memory, **not peak recognizer memory**.
The models are re-created for each run, but OS filesystem caches may remain warm. Without the
explicit argument the instrumentation benchmark is skipped, not reported as measured.

Use the same phrase on at least a lower-memory and a typical target device; report device model,
Android version, RAM, audio duration, three timing samples, PSS, and whether the transcription was
correct. No transcript is logged by the benchmark; do not post private speech or audio. Calculate
decode real-time factor as `inference_ms / audio_ms`; acceleration or small-model decisions wait
for these measurements. No hardware acceleration is enabled by this iteration.

## Diagnostics and limits

On failure, from a workstation with the phone attached:

```bash
adb logcat -d -s CompassVoice:I CompassVoiceBenchmark:I AndroidRuntime:E '*:S'
adb shell dumpsys package org.compass.cng.debug | rg 'versionName|versionCode|RECORD_AUDIO'
adb shell dumpsys meminfo org.compass.cng.debug
```

Return the failing numbered scenario, phone/Android version, visible error and these bounded logs
after checking for unrelated sensitive information. Do not return server credentials or private
audio. Missing models/network failures must leave typed search available. The download needs
GitHub/Hugging Face access but does not send recordings. The model can misrecognize short proper names. Check the editable transcription. Very short words/noise may fail VAD onset;
thresholds require device/cabin evidence before tuning.

The synchronous JNI decoder cannot be killed safely mid-call. Cancellation suppresses delivery
and waits for that call to return before unloading; the UI remains responsive but starting another
recording waits for cleanup. Low-memory/native crashes, OEM audio routing, speech accuracy and
16 KiB-page device compatibility still require hardware evidence. The shipped sherpa ELF LOAD
segments have 16 KiB alignment; static alignment inspection alone is not a device test.

## Quality measurement and operator handoff

For Fairphone 4 acceptance, use recorded utterances covering favorite labels,
addresses, civic numbers, businesses, ambiguous names and silence/noise negatives. Report
raw word errors separately from whether the **correct favorite/place** is recovered; `5` versus
`cinque` need not change the intended destination. Use identical recordings for A/B runs and
separate quiet/cabin conditions. Define a held-out set so rules are not tailored to four examples.
Suggested targets (not achieved results): at least 95% correct simple favorite intents and 90%
correct address/POI requests in quiet, no automatic approximate/ambiguous selection, no false
navigation on noise, and an operator-acceptable latency measured on FP4. Record P50/P95 latency
after end of speech plus model loading time and sampled memory separately.

Test several saved names, including Lavoro.

- An exact label, `vai da <nome>`, `portami alla mia <nome>`, a label with separated/joined words,
  and a favorite with a number pronounced as a word: unique whole-name matches use saved coordinates.
- A slight typo and a partial name shared by two favorites: the saved-places choice must appear,
  with no automatic navigation. Confirm one and verify its coordinates/name.
- `vai al preferito <unknown>`: show the local favorites list, not external search.
- An unrelated external POI still enters normal search. Text search, CNG planning and parking
  remain available. The other reported acoustic errors are still open acceptance cases.

For reproducible recognition checks, follow the [existing WAV benchmark preparation](#reproducible-cpu-benchmark-optional-device-test).
Copy the same WAV again if removed by the timing test. Additionally create a local UTF-8 `voice-expected.txt` containing the intended utterance; do not
commit private audio/reference files. With the matching app/test APK installed and ADB authorized,
from repository root:

```bash
adb shell 'run-as org.compass.cng.debug sh -c "cat > files/voice-expected.txt"' < voice-expected.txt
adb shell am instrument -w \
  -e class org.compass.cng.voice.VoiceBenchmarkTest \
  -e voiceBenchmarkFile voice-benchmark.wav \
  -e voiceBenchmarkExpectedFile voice-expected.txt \
  org.compass.cng.debug.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s CompassVoiceBenchmark:I CompassVoice:I '*:S'
adb shell run-as org.compass.cng.debug rm files/voice-expected.txt
```

With a reference, `normalized_query_exact=0` now fails the test, even if recognition returns text.
Comparison uses command/civic normalization and case/accent normalization; it is **not** WER or
geographic-equivalence scoring. Without a reference the benchmark explicitly logs
`accuracy_measured=0`: a timing-only pass must not be presented as a quality pass. No expected
or recognized transcript is logged. Return the compact output and failing scenario; timing and
normalization success alone do not prove acoustic quality. For UI failures also return a bounded
`adb logcat -d -s CompassVoice:I AndroidRuntime:E '*:S'`, without credentials/private audio.
