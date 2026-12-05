# Vid2Audio Android

A native Android app for extracting audio from videos, merging those audio tracks, and compressing videos in batches.

## Features

- Android system picker with multi-select for local files
- Up to 3 simultaneous audio extractions or 2 simultaneous video compressions
- Per-file status and progress
- M4A output saved in `Music/Vid2Audio`
- Merge completed outputs into one M4A file
- Compress video to H.264 MP4 with AAC audio when present, saved in `Movies/Vid2Audio`
- Completed video compressions show the original and compressed file sizes.
- Split a video into 2–30 approximately equal MP4 parts, saved in `Movies/Vid2Audio/Split`.
- Failed files do not stop the rest of the batch
- History shows each saved result's location and records before/after sizes and percentage saved for new compressions.

All media processing runs on the phone. The app has no internet permission and disables Android app backup. Outputs saved to shared folders can still be backed up by a separate gallery or cloud-backup app if phone settings allow it.

## Run

Open this folder in Android Studio, let Gradle sync, then run the `app` configuration on an Android 10+ device or emulator.

From the command line, use JDK 17 and Android SDK Platform 35, then run `./gradlew :app:assembleDebug`.

## Split a video

Choose **Split video**, add a video, enter the number of parts, and tap **Split videos**. For example, six parts of a 12-minute video are about two minutes each. Each part is exported as an MP4 with its audio when present, and the original video is kept as-is.

## Important technical scope

Choose **Compress video**, add one or more videos, and tap **Compress all**. Compression uses a lower target bitrate and scales large videos to a longest side of about 1280 pixels without enlarging smaller videos. It saves a separate copy. If the original size is available and the output is the same size or larger, the app discards the copy and reports the reason.

This MVP extracts the video's existing compressed audio stream without re-encoding. That makes conversion fast and lossless. The merge operation requires all tracks to share the same codec, sample rate, and channel count. A production version that accepts arbitrary source combinations should add an audio transcoding pipeline (for example, normalize every input to AAC-LC, 44.1 kHz, stereo) before merging.
