# Video Text Reader (v0)

Offline: pick a video -> sample frames -> ML Kit OCR -> new-line detection -> save .txt -> Android TTS.

Build: push this folder to a GitHub repo. Actions > "Build APK" > download artifact
"VideoTextReader-debug-apk", unzip, install app-debug.apk.

Transcript is saved to Download/VideoTextReader/.
Tip: raise "Ignore top/bottom %" to cut out Instagram UI, lower "Check every" for fast videos.
