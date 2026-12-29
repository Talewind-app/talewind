# Talewind

A local-first audiobook player for Android, with a shared Rust core so an iPhone app can reuse it later.

Talewind is derived from [BookPlayer](https://github.com/TortugaPower/BookPlayer) by Tortuga Power and its contributors, and is licensed under the GNU GPL v3 (see `LICENSE`).

## Layout
- `core/`: Rust library (library model, playback state, chapters, bookmarks, sleep timer, clear speech above 2×, shorter pauses, clients for Audiobookshelf, Jellyfin and Plex), exposed to Kotlin via UniFFI.
- `android/`: Kotlin + Jetpack Compose app, Media3 ExoPlayer for playback.
- `android/supporter/`: Talewind Supporter, a small paid app. Having it installed unlocks the extras (speeds above 2×, shorter silences, sharing clips, colors, app icons) in Talewind.
- `android/wear/`: Talewind for Wear OS watches, which controls the player on the phone.  `android/shared/` holds what the two say to each other.

## Cloud storage
Library menu + > *Add a cloud folder* opens Android's own folder picker, so any app that shares its folders there works, such as pCloud's. Install the app, sign in to it, and it's in the picker's menu. iCloud has no Android app. [Round Sync](https://roundsync.com) (free) connects to many other services and shares them too. Cloud books download when played.

Dropbox's own app doesn't share folders, so Talewind signs in to Dropbox itself and then shows it as a drive in the same picker. It only asks to read, and keeps the sign-in encrypted on the phone. This needs a Dropbox app registration: scoped access, Full Dropbox, the scopes `account_info.read`, `files.metadata.read` and `files.content.read`, PKCE allowed, and the redirect address `talewind://dropbox`. Its app key goes in `dropboxAppKey` in `android/gradle.properties` and isn't secret. Without it, Dropbox isn't offered.

OneDrive works the same way: Talewind signs in itself, only asks to read (`Files.Read`), and shows it as a drive in the picker.  This needs an app registration in the [Microsoft Entra admin center](https://entra.microsoft.com), which asks for a free Azure account first.  Choose accounts in any organization and personal Microsoft accounts, and add `talewind://onedrive` as a custom redirect address under *Mobile and desktop applications*.  The application (client) ID goes in `onedriveClientId` in `android/gradle.properties` and isn't secret.  Without it, OneDrive isn't offered.  Folders that others share with you and the Personal Vault don't show up.  Signing out makes Talewind forget the account; to take back the permission as well, remove Talewind in your Microsoft account's privacy settings.

## Music
Library menu + > *Music* plays the MP3s and other music files on the phone, once Android is told to allow it.  The list comes from Android, which leaves out podcasts, ringtones and its Audiobooks folder.  `core/src/music.rs` sorts it into artists and albums, and leaves out `.m4b` files and every file that's in the book library.

It also signs in to a music server that works with Subsonic apps, such as [Navidrome](https://www.navidrome.org).  It shows the artists, albums and songs, searches them, and plays an album from start to end.  Music has a player of its own (`Music.kt`), apart from the books: it keeps no places, never rewinds and has no speed.  Starting music pauses a book, and the other way around.

The addresses of songs and covers hold the sign-in, so they never go to the notification, the log or the cache.  `core/src/servers/subsonic.rs` talks to the server.

## Backups
Settings > *Backup* writes the library, places, bookmarks, podcasts and settings to one file, in any app that shows up in Android's file picker.  `core/src/backup.rs` makes and reads it.  It has no audio and no sign-ins: of a server it only keeps the addresses, the username and the names of extra headers.  On another phone the same audio files have other addresses, so restored books wait for their files, and are recognized by name and length when they're added again.

## Feedback
Settings > *Send feedback* takes problem reports and ideas. An idea goes with the versions of Talewind and Android only. A problem report collects the version, the phone, the state of downloads and syncing, the last crash or freeze, and the app's log. `core/src/report.rs` takes out sign-ins, addresses, e-mail addresses and book names, and the person can read the result before sending it. Both become issues in the public GitHub repository in `reportRepo` in `android/gradle.properties`. The app sends them to the service in `feedbackService`, so nobody needs a GitHub account. When that's empty or doesn't answer, the app can open a new issue instead and copy the report, which the person pastes there. While `reportRepo` is empty, the share menu opens. New log lines go through `AppLog` and name books by number.

### Feedback service
`feedback/` is a small [Cloudflare Worker](https://developers.cloudflare.com/workers/) that creates the issues. It's open to anyone, so it takes at most 5 reports an hour and 10 a day from one sender, and 60 a day in all (`worker.js` has the numbers). It keeps no internet addresses, only a scrambled form of them for a day.

- Tests: `node --test` in `feedback/`, with Node 22 or later.
- Put it online: `npx wrangler deploy` in `feedback/`.
- It needs a fine-grained GitHub token for the feedback repository only, with *Issues: Read and write*, as the secret `GITHUB_TOKEN`: `npx wrangler secret put GITHUB_TOKEN`, or the Worker's settings on Cloudflare. It never goes in the app or in this repository.
- Opening its address shows `"ready":true` once the token is set. When the token expires, sending fails and Cloudflare's log says 401: make a new one and set it again.

## Single sign-on for Audiobookshelf
Servers > Audiobookshelf > *Use single sign-on* signs in on the page of the service the server uses, in the browser.  The server's admin has to allow Talewind first: in Audiobookshelf's authentication settings, add `talewind://audiobookshelf` to *Allowed Mobile Redirect URIs*.  The service itself needs the redirect address that Audiobookshelf's own app needs too, `https://YOUR-SERVER/auth/openid/mobile-redirect`.

## Android Auto
Talewind shows up in Android Auto by itself once it's installed from Google Play. A build from anywhere else is hidden until you allow it: in Android Auto's settings on the phone, tap *Version* ten times, open *Developer settings* from the menu, and turn on *Unknown sources*.

## Roadmap
1. Local player: import (files, linked folders that pick up new books, cloud folders, files from other apps, multi-file books, video, PDFs that come with a book, its ebook that can follow the audio, chapters from .cue files), folders, your own order, chapters, bookmarks, listening history, sleep timer, speed, autoplay. In.
2. Servers: Audiobookshelf, Jellyfin and Plex (browse by title, author and series, stream, two-way progress, Cloudflare Access, a home and an outside address for one server, background downloads) are in.
3. Android Auto and starting from headphones are in. A home screen widget and listening stats with goals, milestones and types of books are in too.  Books can be linked to Hardcover.  Podcasts have a section of their own, and so does music, from the phone or a Subsonic server. A Wear OS app controls the player on the phone.  Next: playing books on the watch itself.
4. Optional cloud sync (own backend).
5. iPhone app on the same core.

## Alarm
Settings > Alarm goes on with the last book at a set time, once or on chosen days.  Android asks to allow alarms the first time.  The phone's own alarm sound rings instead when the book can't play, or when the last one is finished.

## Building
To help with Talewind, see [CONTRIBUTING.md](CONTRIBUTING.md).

Requirements: Rust, `cargo install cargo-ndk`, `rustup target add aarch64-linux-android x86_64-linux-android`, Android Studio (SDK 35 + NDK).

- Core tests: `cargo test`
- Android: open `android/` in Android Studio and run. Gradle builds the Rust core with cargo-ndk and generates the Kotlin bindings before each build.

## Releasing Talewind Supporter
Talewind trusts the Supporter app only when both are signed with the same key. On Google Play, when you set up app signing for the second app, choose to use the same key as the first one. With a key of its own, buying it would unlock nothing.
