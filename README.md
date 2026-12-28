#  VoiceDiary

A private, encrypted voice and text diary app for Android. Write entries, record your thoughts, track your mood, and reflect on your journey — all stored securely on your device.

---

## About This Project:

I'm a 300-level Software Engineering student, and this is my first vibe-coded Android app.

I noticed most diary apps don't have proper voice recording built in, so I decided to build one that does — with encryption, mood tracking, reminders, and more. Also wanted to see how far I could push vibe coding as a development approach. Turns out, pretty far.

---

## Features:

- **Voice Recording** — Attach voice notes to any diary entry using your microphone
- **Speech-to-Text** — Transcribe a saved clip at playback speed on Android 13+ with a compatible on-device recognizer, installed language model and audio permission. Support for prerecorded audio depends on the device.
- **Encrypted Storage** — SQLCipher protects the database. Drafts, photos and recordings use separate application-level encryption. Explicitly shared media, text and PDFs are readable by their recipients.
- **PIN & Biometric Lock** — Protect your diary with a PIN and optional fingerprint unlock
- **Mood Tracking** — Tag entries with a mood and visualise your emotional patterns over time
- **Photos** — Attach images from your gallery to your diary entries
- **Color Palettes** — Choose from several color presets (Ocean, Forest, Sunset, Rose, Slate) or use Dynamic Color
- **Calendar View** — Browse past entries by date on an interactive monthly calendar
- **Search** — Search across entry titles, body text, and tags instantly
- **Writing Stats** — Track your total entries, word count, writing streak, and mood distribution
- **Notifications & Reminders** — Set a daily reminder to write and receive a weekly summary
- **Themes** — Light, Dark, AMOLED, and System modes with font size options
- **Backup & Restore** — Export active entries with optional media as a password-protected `.vdiary` file. Trash and settings are excluded.
- **Export** — Share entries as text or export as PDF
- **Trash** — Deleted entries go to trash first, with restore and permanent delete options

---

## Tech Stack:

| Layer | Technology |
|---|---|
| Language | Kotlin |
| UI | Jetpack Compose + Material 3 |
| Architecture | MVVM + Clean Architecture |
| Dependency Injection | Hilt |
| Database | Room + SQLCipher (encrypted) |
| Audio Playback | ExoPlayer (Media3) |
| Audio Recording | AudioRecord, AAC-LC and MediaMuxer |
| Background Work | WorkManager |
| Preferences | DataStore |
| Async | Kotlin Coroutines + Flow |

---

## 🚀 Getting Started

### Prerequisites
- Android 8.0 (API 26) or higher
- ~50MB free storage

### Recording audio

New recordings prefer 48 kHz mono AAC at 96 kbps, with 44.1 or 16 kHz fallback. Mic gain starts at +6 dB. Use the gain buttons to adjust it between -6 and +12 dB. A soft limiter rounds off loud peaks. The meter displays the level after gain. If the input stays very quiet for three seconds, check the microphone opening and input route.

Recordings stop automatically at ten minutes of captured audio. Closing the recording sheet asks before discarding. If a finalized clip cannot be saved, keep the app open, free some space and tap **Retry save**. An unsaved recording lives only in the running process. Force-stopping or restarting the app can lose it.

The first successful attachment saves its parent entry. Later text edits are kept as encrypted drafts until saved or discarded. Discarding unsaved changes keeps previously saved attachments. Deleting a voice note hides it from the entry and exports. Its file remains until permanent deletion of the parent entry.

For transcription, leave the entry open for roughly the length of the clip. VoiceDiary feeds the saved audio to the on-device recognizer at normal playback speed to prevent dropped words. Recognition accuracy depends on the installed model and recording.

### Backups and upgrades

Choose **Settings > Export all entries**, set a password of at least 12 characters and choose a destination. Keep the password separately. Losing it makes the backup unusable. Use **Import backup** to restore it. Leave the password blank for older ZIP backups. Existing plaintext exports stay unchanged.

The first launch upgrades older private attachments and drafts in place. Keep free space for an encrypted copy of the largest attachment. A restore temporarily needs space for every included attachment. Retrying a restore fills in missing media on entries with matching creation time, title and body. Restoring can also bring back attachments you removed after the backup.

Restore allows up to 256 MiB per expanded attachment and 8 GiB of expanded attachments per archive. Allow an additional 64 MiB of free space plus encryption overhead. Matches in Trash are skipped and reported. When a missing file prevents export, repair it or deselect its media type to make a partial backup. Such a backup omits that entire media type.

### Building

Use JDK 21, Android SDK Platform 36.1 and the Gradle wrapper. On Windows run `./gradlew.bat testDebugUnitTest assembleDebug lintDebug`.

Debug builds install as **VoiceDiary Test** (`com.shushino.voicediary.debug`) alongside the release app. Run `./gradlew.bat connectedDebugAndroidTest` on an empty test installation. The editor test enters synthetic text and recreates the activity. The backup test uses independent encrypted databases and synthetic attachments.

Release builds are unsigned unless you set all four environment variables below. Keep the keystore and its passwords outside Git.

- `VOICEDIARY_KEYSTORE` points to the release keystore.
- `VOICEDIARY_STORE_PASSWORD` unlocks it.
- `VOICEDIARY_KEY_ALIAS` selects the signing key.
- `VOICEDIARY_KEY_PASSWORD` unlocks that key.

The GitHub APKs through v1.2.1 use the original debug certificate for update compatibility. The v1.2.0 and v1.2.1 release builds have debugging disabled. An APK signed with a new key cannot directly update those installations. Verify a restorable backup on a second device before uninstalling anything. Uninstalling deletes local diary data.

### Install via APK
1. Download the latest APK from the [Releases](../../releases) page
2. On your Android device, enable **Install from unknown sources** in Settings
3. Open the downloaded APK and install

---

## License:

This project is licensed under the MIT License — see the [LICENSE](LICENSE) file for details.

---

## Libraries Used:

Built with the following open source libraries:
- [Jetpack Compose](https://developer.android.com/jetpack/compose)
- [Room](https://developer.android.com/training/data-storage/room)
- [SQLCipher for Android](https://www.zetetic.net/sqlcipher/open-source/)
- [Tink](https://developers.google.com/tink/) (streaming encryption)
- [Hilt](https://dagger.dev/hilt/)
- [ExoPlayer / Media3](https://developer.android.com/media/media3/exoplayer)
- [WorkManager](https://developer.android.com/topic/libraries/architecture/workmanager)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore)
- [Coil](https://coil-kt.github.io/coil/) (Image loading)
- [Accompanist](https://google.github.io/accompanist/) (Permissions)


[![RepoRanker](https://reporanker.com/repos/Shushino/Voice_Diary/badge)](https://reporanker.com/repos/Shushino/Voice_Diary)
