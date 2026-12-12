# Jami Android

The Jami client for Android

| App | CI
| :-: | :-: |
| [![Download on the Play Store](https://img.shields.io/badge/download-play%20store-blue.svg)](https://play.google.com/store/apps/details?id=cx.ring) [![Download on F-Droid](https://img.shields.io/badge/download-fdroid-blue.svg)](https://f-droid.org/repository/browse/?fdid=cx.ring) | [![Build Status](https://jenkins.jami.net/buildStatus/icon?job=client-android)](https://jenkins.jami.net/job/client-android/)

## Environment

### Submodule

Download the project including the daemon submodule with:

```sh
git clone --recursive https://review.jami.net/jami-client-android
```

Or to download the daemon submodule from the existing project directory:

```sh
git submodule update --init --recursive
```

### Dependencies

Make sure to have autotools, autopoint, swig, yasm, m4, Ninja, CMake and Meson
available on your system. Meson builds leancrypto for GnuTLS post-quantum support.

> [!WARNING]
>
> Jami needs at least swig 4.2 to work. Else it will raise errors at compilation.
> See if the package is available with this version from your package manager, else you will need to install it [from sources](https://github.com/swig/swig).

##### On Debian/Ubuntu

```sh
apt install cmake build-essential swig yasm ninja-build meson m4 autotools-dev autopoint libtool
```

##### On Arch

```sh
pacman -S cmake ninja meson automake swig yasm m4 patch autoconf pkgconf
```

##### On macOS:

```sh
brew install cmake ninja meson automake autotools libtool pkg-config rustup yasm swig
"$(brew --prefix rustup)/bin/rustup" default 1.97.1
```

The Rust toolchain is required by the yffi collaborative-editing dependency.
Its Android targets are installed automatically when the dependency is built.

When using brew on macOS, the 'libtoolize' binary might be available as 'glibtoolize'.
In that case, the following command makes it avaialble to the build system:

```sh
ln -s /opt/homebrew/bin/glibtoolize /opt/homebrew/bin/libtoolize
```

### Android SDK & NDK

Make sure to have the Android SDK and NDK available.

## Build instructions

### With Android Studio:

* Add 'jami-android' in Android Studio
* Click on build
* Enjoy!

### With the command line:

```sh
cd jami-client-android/jami-android
./gradlew assembleDebug
```

### Troubleshoot

Jami Android doesn't use the system's `pkg-config`; it builds its own version with custom parameters to support cross-compilation. However, after cleaning the project, `pkg-config` may not be rebuilt, which could result in falling back to the system's version, leading to errors when attempting to locate shared libraries.

```sh
cd jami-client-android/daemon/extras/tools
./bootstrap && make .pkg-config
```

## Contact lists

In a Jami contact's details, use **Contact lists** to select existing lists or
create new ones. A contact can belong to multiple lists; deselect all of them
to remove that contact from every list. The conversation list has one filter
row with All, Contacts, Groups, Feeds, and contact lists. Select either a
conversation type or a contact list. Use the trailing **+** button to name a
list and choose its contacts. Canceling does not create an empty list. Lists
remain available as long as they contain at least one active contact. Lists
apply to individual contacts, not groups or feeds, and are not available for SIP
accounts or unknown contacts. Back returns a filtered conversation list to All.

List names appear as end-aligned, wrapping pills in contact details, with the
first line aligned with the **Contact lists** field. In the conversation list,
a compact, single-line summary sits beside contact names without adding another
row. Up to two list names are shown if space allows; extra lists are represented
by a `+N` pill. Accessibility descriptions retain all list names.

The Android share screen also offers contact list chips. Selecting one asks for
confirmation with the recipient count, then queues the text and/or files
individually to the list's current, unblocked contacts on that account; it
does not create a group. Recipient membership is checked again before sending.
Each recipient gets a separate file copy, and temporary share copies are removed
afterward. The operation survives screen rotation. Failures are reported,
including partial completion; there is no automatic retry that could duplicate
messages. Other recipients are still attempted if one recipient fails.

Contact lists are private to the account and are never sent to the contact.
They use the daemon contact metadata API: the `tags` register contains a UTF-8
JSON array of trimmed, unique, case-sensitive list names, with `[]` representing
no list memberships.
Only that register is patched, leaving other contact metadata untouched.
The daemon persists the data, includes it in account archives, and synchronizes
it with the account's other devices over existing sync connections and on
reconnection. Concurrent edits use the daemon's last-writer-wins rule for this
register. Metadata change signals update list memberships and filters without
restarting the app. Removing and re-adding a contact retains its list memberships.

## Feed resubscription

When a follower leaves a Feed, it disappears from subscribed conversations and
appears under **Joinable Feeds** in the **Feeds** filter. Open its existing request
preview and choose **Join Feed** to resubscribe, or **Dismiss** to remove the
invitation. Leaving does not automatically resubscribe or keep fetching Feed
activity. Retained invitations are restored after restarting the app and
synchronized with the account's other devices.

This uses the daemon's ordinary conversation requests; Android does not create
replacement invitations or maintain separate rejoin state. It requires daemon
support for retained Feed invitations and peers supporting follower leave commits
(see [ADR-013](daemon/doc/adr/ADR-013-retain-feed-invitations-after-leaving.md)).
Older peers may reject the leave commit. Admin behavior, moderation, and ordinary
conversation departures are unchanged.

## Backup and device transfer

Android cloud backup is disabled. System backup and restore are disabled on
Android 15 and earlier to avoid restricted backup processes interfering with
normal app startup. Manual account export and import remain available. Android 16
and later allow device-to-device transfer of the daemon configuration, account
directories, local archives, conversations, locally stored attachments, history
databases (including SQLite sidecars), profiles, and a versioned snapshot of
reviewed display and privacy preferences. Within account data, only the device
identity files (`ring_device.key` and `ring_device.crt`) are excluded. Symbolic
links are not followed. Push tokens, Android Keystore-bound biometric preferences,
logs, and other application-local state outside the account directories are not copied.

The daemon must be stopped throughout export, restore, and replay. Backup-agent
activation and native startup share a lock, and backup invalidates queued starts.
Service and push requests made during backup are dropped, while activity startup
can resume afterward. If Android binds the agent into a process with a running
daemon, the transfer fails rather than copying live data or stopping an active session.
The manifest opts out of restricted backup mode on Android 16 and later. On
older devices that ignore the manifest backup opt-out for device transfers, the
data-extraction rules exclude all app data. Legacy full-backup rules are disabled.
Daemon startup is demand-driven, not a side effect of creating the Application
for backup or restore.

The backup agent has no Hilt dependency and does not initialize the daemon. Account
data is streamed directly into Android's backup transport, without first creating
a second local archive. Restores are staged outside the live data and require a
versioned completion marker with a matching file count. Only after restore finishes
are they published for replay before normal runtime startup. Interrupted restores
and legacy account payloads without the marker are discarded. Replay replaces each
transferred account directory, so an existing destination device identity cannot
survive the restore; interrupted replay resumes before the daemon can start.

On first normal startup, the daemon's existing migration flow regenerates the device
identity from the transferred local account archive. Unprotected archives migrate
automatically; protected archives require the account password through the existing
migration UI. The source device's identity remains untouched. Attachments stored
only outside Jami's private account directories are not included.

New cloud exclusions do not delete historical backups already held by a transport.
Cross-platform transfers are not enabled. When Android supplies nonzero restore
transport flags, the agent accepts only Android device-to-device transfers.
When flags are unavailable, the agent still requires a valid transfer payload.

Focused regression tests live in `PortableSettingsBackupTest` and run with
`./gradlew :app:testNoPushDebugUnitTest --tests cx.ring.backup.PortableSettingsBackupTest`.
Before release, also verify the policy with Android's cloud and D2D transports on
physical devices, including password-protected and unprotected account migration,
new device IDs, conversation and attachment integrity, interrupted restore/replay,
and concurrent background wakeups. A process with a running daemon must reject
account transfer; a cold backup process must complete it without starting the daemon.

### Emulator transport integration test

`NativeBackupTransportTest` and `jami-android/tests/backup_transport.py` exercise
the actual Android BackupManager/LocalTransport and native daemon, not Robolectric.
Use a **disposable, rootable Google APIs emulator** (tested on Android 17, arm64).
The runner clears `cx.ring` data and changes backup settings on the selected VM;
it refuses physical devices and requires explicit reset consent.

Build both APKs from the current sources, then run:

```sh
cd jami-android
./gradlew :app:assembleNoPushDebug :app:assembleNoPushDebugAndroidTest -Parchs=arm64-v8a
python3 tests/backup_transport.py --serial emulator-5580 --reset-test-app
```

Set `ANDROID_HOME` or pass `--adb` if needed. The emulator must already be booted.
The native fixture is skipped by ordinary instrumentation runs; the host runner
selects each phase and supplies `backupTransport=true` and an independent restore
oracle.

The test creates password-protected and unprotected native accounts with real
conversation messages, binary attachment fixtures and SQLite databases with
uncheckpointed WALs. It checks cloud/iOS-transfer rejection, byte-for-byte D2D
export and restore, unchanged source credentials, rejection of an incomplete
transport archive, cold-process startup gating, portable preferences and
device-local exclusions. After clearing and restoring application data, it starts
the actual daemon and verifies regenerated device IDs, unchanged account IDs,
readable messages, attachments and WAL-backed database rows, and rejection of an
incorrect archive password before successful migration. Protected-account
conversation loading is checked in the same process, without a restart. Finally,
it launches the real activity and verifies that D2D export refuses to copy data
while the native daemon is running.

## Android UI tests

Deterministic UI checks run locally with Robolectric on Android 9 and Android 14:

- `AccountCreationTest`: real wizard fragments and registration dialog, with a
	mocked account service and a controlled RxJava debounce clock. Covers username
	availability, password validation, optional password controls, and registration
	submission. The previous valid-username test only checked the loading state;
	its replacement also checks that a successful lookup enables the next button.
- `ChangePasswordDialogTest`: short and mismatched passwords, successful submission,
	password removal, cancellation, keyboard submission, and error correction.
- `ConversationChooserTest`: color and emoji selection, callback values, dismissal,
	and cancellation.
- `ConversationMotionTest`: sent messages push the visible stack together, even
	with batched sends or a history rebind as the reply composer collapses.
- `MessageStatusViewTest`: the awaiting-delivery clock keeps its label across
	rebinds, stays static with animations disabled, and clears on delivery.

These tests use real Android views and lifecycle callbacks, do not initialize the
native daemon, and need no emulator, network, downloaded images, or ordered test
state. The Hilt service replacements are confined to the JVM test source set.
Twelve independent Espresso validation cases have moved to these local tests.

Run the local app suite from the Android project directory. The native-build task
exclusions avoid the existing Kotlin build dependency on the Android JNI build:

```sh
cd jami-android
./gradlew :app:testNoPushDebugUnitTest -Parchs=arm64-v8a \
	-x ':app:buildCMakeDebug[arm64-v8a]' \
	-x ':app:configureCMakeDebug[arm64-v8a]'
```

The equivalent flavor tasks are `:app:testWithFirebaseDebugUnitTest` and
`:app:testWithUnifiedPushDebugUnitTest`. Add `--tests cx.ring.account.AccountCreationTest`
to select a single test class. The unit-test tasks also run the collaborative
editor's JavaScript tests; `-x :app:testCollabEditor` limits the run to JVM tests.
Use the Android Studio JDK as `JAVA_HOME` when the shell has no suitable JDK.

Espresso remains under `app/src/androidTest` for integration coverage that
Robolectric cannot replace faithfully: real account creation and archive recovery,
nameserver registration, contact invitations over DHT, peer message delivery and
editing, native conversation-setting persistence, camera/gallery integration, and
biometric enrollment. Run these on a device or emulator with the Android native
library. The chooser integration scenarios remain because they also verify that
the selected values reach the conversation, not just that the picker returns them.

## Update translations

Update translations using the Transifex client (tx) :
```sh
./update-translations.sh
```

## Generate new release commit

Generate a new release commit updating the version code and version string:
```sh
./update_version.py --commit
```

## Report issues

Report issues on Gitlab:
https://git.jami.net/savoirfairelinux/jami-client-android
