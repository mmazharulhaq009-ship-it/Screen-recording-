# DualCapture engine notes

## Modules
| Class | Owns |
|---|---|
| MainActivity | permissions, consent, UI, library |
| RecordingService | foreground state, lifecycle, sync beep, cleanup |
| ScreenRecorder | VirtualDisplay, H.264 + AAC MediaCodec, MediaMuxer |
| FaceCamRecorder | CameraX VideoCapture (front), no Preview |
| Storage | MediaStore names, listing, free space |

## Foreground service
Types: `mediaProjection|camera|microphone`, each with its FOREGROUND_SERVICE_* permission.
Order: visible activity -> runtime permissions -> consent -> start service -> startForeground -> getMediaProjection -> register callback -> createVirtualDisplay (once per consent).

## Audio
One source per file, so there is no mic contention:
- Screen file: internal media/game audio (AudioPlaybackCapture). Apps can opt out; calls and DRM audio are not captured.
- Facecam file: microphone.
The beep reaches the mic only through the speaker. With headphones, clap as well.

## Orientation and presets
Screen size and camera rotation are fixed at start. Rotating mid-take letterboxes the screen video.
720p30 6 Mbps, 1080p30 10 Mbps, 1080p60 16 Mbps. FPS is an encoder hint; the device decides the real rate. Facecam: 720p or nearest.

## Staying alive
The foreground service with a notification is the supported protection. On aggressive OEM builds, set DualCapture's battery use to Unrestricted.
It cannot override: another app opening the camera, a force stop, or screen lock ending capture (newer Android 15+).

## States and recovery
Idle -> Busy -> Recording -> Busy -> Idle(message)
- Consent denied / start fails: clean up, show reason.
- Camera lost: keep recording screen, show warning. No auto-resume.
- Projection revoked or encoder error: finalize both files, stop.
- Process killed: START_NOT_STICKY; the unfinished MP4s are likely unplayable.
