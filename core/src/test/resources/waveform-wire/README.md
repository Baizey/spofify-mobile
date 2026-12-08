# Synthetic Go waveform wire pair

These are exact ready-response bodies for the same synthesized 1 kHz FLAC tone (`tone`), served by `GET /api/library/tracks/tone/waveform`. No real library or account data is used. The two test runs independently publish the recording, so `sourceGeneration` is opaque and can differ. The original waveform fields are equal; only the post response adds `integratedLoudnessLufs: -21.1`.

| Fixture | `spofify-go` commit | `SPOFIFY_WAVEFORM_WIRE_PHASE` |
| --- | --- | --- |
| `pre.json` | `8a78f6ed477c1935e1f9f68a6bc4484f57081429` | `pre` |
| `post.json` | `dffed18817d12d368dee1db80e008aab751698e4` | `post` |

To regenerate, run `SPOFIFY_WAVEFORM_SYNTHETIC=1 SPOFIFY_WAVEFORM_WIRE_PHASE=<phase> go test -count=1 -v -run '^TestAudioAnalysisFromPublicationAndSamePathReplacement$' ./cmd/spofify` on each revision using the same installed FFmpeg/ffprobe. On the pre revision, add `-overlay` with a Go overlay JSON that maps the absolute `cmd/spofify/processing_analysis_test.go` path in that checkout to the same test file from the post revision. Do not overlay production code. Save the JSON after `SYNTHETIC_WAVEFORM_WIRE ` in the successful test log, with a final newline, as the corresponding fixture.
