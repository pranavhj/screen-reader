# Screen Reader

## State
Currently: mic button added, build passing
Last session: 2026-04-02

## Done
- Copied project from sf_windows/AndroidStudioProjects/ScreenReader/
- Fixed Linux build: added buildToolsVersion "33.0.1", installed Android SDK + Java 17 natively
- Successfully built debug APK (45MB) at ScreenReader/app/build/outputs/apk/debug/app-debug.apk
- Committed and pushed to GitHub: https://github.com/pranavhj/screen-reader
- Added second floating mic button: tap to STT via Android SpeechRecognizer, copies result to clipboard, red visual feedback during recording, draggable, positioned below main OCR button

## App architecture
- MainActivity: permission flow (overlay, MediaProjection, notifications), start/stop/toggle UI
- ScreenCaptureService: foreground service, floating overlay button, screen capture via MediaProjection, ML Kit OCR, TTS readout, Groq API for text cleaning
- ScreenChangeDetector: diff logic to detect when screen content has changed (auto mode)
- AppLogger: logging wrapper
- Two modes: MANUAL (tap to read) and AUTO (continuous watch, reads on change)

## Next
- Awaiting user direction
- Consider: pulse animation on mic button during recording

## Key decisions
- ML Kit text recognition: bundled (no Play Services dependency)
- Groq API: used for cleaning/summarizing raw OCR text before TTS
- Min SDK 26 (Android 8.0), target SDK 33
- Java 8 source/target compat (not 17, despite Java 17 runtime)
