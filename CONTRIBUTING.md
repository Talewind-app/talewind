# Working on Talewind

Thanks for helping!  This page covers how to pick something to work on, build it, and get it merged.

## Pick an issue
The [issues](https://github.com/elric667/talewind/issues) hold all the coming work.

| Label | Meaning |
| --- | --- |
| `planned` | Decided.  Free to pick up. |
| `idea` | Not decided yet.  Ask in a comment, and wait for a yes before you build it. |
| `testing` | Needs trying on real phones, cars or servers.  Often no code is needed. |
| `good first issue` | A good place to start. |
| `size: small`, `size: medium`, `size: large` | Hours, days, or weeks. |

- Say in a comment that you're taking an issue, so that nobody does it twice.
- For a large one, post a short plan first, and split it into several pull requests.
- If there's no issue for what you want to do, open one first.
- Ask before you make something a paid extra, or a paid extra free.

## Set up
You need:
- Rust, with `rustup target add aarch64-linux-android x86_64-linux-android` and `cargo install cargo-ndk`
- Android Studio with SDK 35 and NDK 27.2.12479018
- Java 17 (the one in Android Studio may be newer, so choose 17 under Settings > Build Tools > Gradle)

`cargo-ndk` finds the NDK through `ANDROID_NDK_HOME`, so point that at the NDK's folder if the build can't find it.

## Build and test
Build on your own computer.  GitHub only builds releases.

- **Core tests:** `cargo test`
- **App:** open `android/` in Android Studio and run it.  Gradle builds the Rust core and the Kotlin bindings first.  Without Android Studio, run `gradle assembleDebug` in `android/` with Gradle 8.11.1.

Test on a phone or an emulator, with made-up or free books.

## Where things go
- `core/`: rules and data that an iPhone app would need too, such as the library, chapters, sleep timer and servers.  Add tests here.
- `android/app/`: screens, playing, downloads and everything else that's only for Android.
- `android/supporter/`: the small app that unlocks the extras.

A few rules:
- A library that's already on a phone must survive an update.  A change to the database needs a migration and a test.
- A new error enum in the core needs `#[uniffi(flat_error)]`, or its message is empty in Kotlin.
- Never commit passwords, keys, server addresses, books or APKs.
- Talewind is licensed under the GNU GPL v3.  A new library must have a license that fits with it.

## Send your change
1. Make a branch from `main`, named `Talewind/short-topic`.  Don't push to `main`.
2. Keep it to one feature or fix.
3. Open a pull request.  Say what changes for the person using the app, what you tested and on which device, and what you didn't try.
4. Write `Closes #12` in it, with your issue's number, so that merging closes the issue.
5. The maintainer reviews and merges it.

## Make a release
This is for the maintainer.
1. Raise `talewindVersionCode` and `talewindVersionName` in `android/gradle.properties`, which the phone and watch apps share.  Talewind Supporter has its own in `android/supporter/build.gradle.kts`, for when that app changed.  Merge that.
2. Tag it on `main` and push the tag:
   ```
   git tag v0.2.0
   git push origin v0.2.0
   ```
3. GitHub tests and builds both apps.  They're at the bottom of the run's page under Actions.

To build any branch without a release, use Actions > Android build > Run workflow.  These are still debug builds.  Signed ones are made on a computer that has the key, as below.

## Make the files for Google Play
Only for whoever keeps the signing key.  The key and its password never go in the repository.

1. Raise `talewindVersionCode`, because Google Play never takes a number twice.
2. Point `talewindSigning` at a file outside the repository that has `storeFile`, `storePassword`, `keyAlias` and `keyPassword`.  Then, in `android/`, run:
   ```
   gradle :app:bundleRelease :wear:bundleRelease :supporter:bundleRelease -PtalewindSigning=/path/to/signing.properties
   ```
3. The `.aab` files are in each app's `build/outputs/bundle/release/`.

**Talewind and Talewind Supporter have to reach people signed with the same key,** or Talewind won't see the Supporter app.  Google Play makes a new key for every app unless you tell it otherwise, so choose the key for both under App signing in the Play Console before anyone installs them.

An app signed with this key can't update a test build, which has the debug key.  Testers uninstall the test build first, and lose its library and places.
