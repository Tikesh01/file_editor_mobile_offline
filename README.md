# EditFile

An ad-free, offline-first Android document reader and editor written in Kotlin.

## First release scope

- Opens local files with Android's system picker and files shared from other apps.
- Reads PDF, TXT, DOCX, and PPTX files without network access.
- Edits TXT files directly.
- Provides basic plain-text editing for the normal document text in DOCX and PPTX files.
- Renders PDF pages on-device with Android's `PdfRenderer`.
- Uses no ad, analytics, cloud-sync, or internet SDKs. The manifest has no `INTERNET` permission.

## Important limitation for DOCX and PPTX editing

The first editor changes existing text nodes while retaining the existing OOXML document package and layout containers. It does not yet add formatted paragraphs, tables, images, animations, comments, or slide objects. Save a copy before editing important documents. PDF editing and annotation are planned for a later feature phase.

## Open in Android Studio

1. Install the current stable Android Studio.
2. Select **Open** and choose this `EditFile` folder.
3. Let Gradle download the free Android build dependencies.
4. Select your Realme phone with USB debugging enabled, then run the `app` configuration.

The app itself stays offline once installed. Android Studio needs internet only when it initially downloads build dependencies.

## Build an APK with GitHub Actions

The repository includes [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml). Push this folder to a GitHub repository, then open the repository's **Actions** tab and run **Build EditFile APK**. When it completes, download the `EditFile-debug-apk` artifact. Its APK is ready to install on your phone.

The workflow uses GitHub's Ubuntu runner, Java 17, Android SDK 35, and Gradle 8.9. The Android setup action installs the command line tools and accepts the SDK licenses before the workflow calls `sdkmanager`. It is set to build only a debug APK and does not need Android Studio or a Gradle wrapper in the repository.
