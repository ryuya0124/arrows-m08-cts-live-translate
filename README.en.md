# CTS Live Translate

[日本語](README.md) | **English**

A Vector module for FCNT **arrows Alpha (M08 / Android 16)** that enables the Google app's **"Translate as you scroll" (Live Translate)** inside Circle to Search. Includes a bilingual (Japanese / English) companion settings app.

Starting from v1.1.0, this module targets both the Google app (`com.google.android.googlequicksearchbox` and its subprocesses) and the system framework (Vector scope `system` / process `system_server`) without modifying the system partition or Google APK.

## Requirements

- **Vector** supporting libxposed API 102
- An environment where Circle to Search works and a Google app build that includes scroll translation
- Android 15 (API 35) or newer to install the settings app (designed for arrows Alpha M08)

## Initial Setup

1. Install the APK from [Releases](https://github.com/ryuya0124/arrows-m08-cts-live-translate/releases) and enable the module in **Vector** for both **Google** and **System Framework**.
2. **Reboot the device once** (required on first setup or when upgrading from v1.0.0 so the system framework hook loads).
3. Open **CTS Live Translate** and verify that System Framework shows as active (latest) and **Translate as you scroll** is ON. Ensure **Display over other apps** is granted to the Google app.

## Usage

1. Open any page you want to translate and long-press the navigation bar to launch Circle to Search.
2. Tap the translate icon and choose **Translate as you scroll**.
3. Confirm the screen-sharing prompt if shown; translation will follow as you scroll.

## Settings

| Setting | Default | Description |
| --- | --- | --- |
| Translate as you scroll | ON | Advertises `CONTEXTUAL_SEARCH_LIVE_TRANSLATE` to the Google app and supplies temporary screen-sharing token info when launching Circle to Search. |
| Supplement Circle to Search capability | OFF | Advertises `CONTEXTUAL_SEARCH` to the Google app on devices that do not declare the system feature natively. Does not modify navigation bar gestures or assistant settings. |

Changes are saved in Vector's shared preferences and take effect on the next feature query. If the Google app caches an older result, force-stop it once via **Google app info** and re-launch Circle to Search.

## How It Works & Limitations

- **Google app**: Supplements `CONTEXTUAL_SEARCH_LIVE_TRANSLATE` for `ApplicationPackageManager#hasSystemFeature` and `getSystemAvailableFeatures`.
- **System framework**: Adds a temporary `MediaProjection` Binder to the `Intent` returned by `ContextualSearchManagerService#getContextualSearchIntent` only when `EXTRA_MEDIA_PROJECTION` is absent. The module itself never captures or stores screen contents.
- **Crash protection**: Automatically disables hooks for a process if it crashes 3 times within 10 minutes before reaching 10 seconds of stability, and can be reset from the companion app.
- **Open Source Licenses**: Full license texts for the app and bundled libraries are accessible from the settings screen.

## License

[MIT License](LICENSE)

## Support development

If this project helps you, consider supporting my work on [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Support development](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
