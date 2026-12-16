# Synthetic Go waveform response

`tone.json` is the exact response from `GET /api/library/tracks/tone/waveform`
for a synthetic FLAC tone with varying amplitude, not library or account data.
This one-second mono recording yields 2,048 `energy-u8-v1` levels and −24.7 LUFS.
Replaying the publication on `spofify-go` revision
`1cc304ab49019474dd025d5c21fb6449478db7f0` reproduces the response apart from
the opaque `sourceGeneration`, which can differ between publications.

Keep the original response bytes, including the final newline. The core parser
and Android unit tests share this file. The 56 displayed levels are calculated
independently from the captured bins using the [display reduction](../../../../../docs/player-layout.md#waveform-seek).
