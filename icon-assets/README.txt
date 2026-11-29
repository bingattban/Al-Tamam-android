Al-Tamam V8 Phase 77 — Adaptive launcher artwork

Source of truth: app/src/main/res/drawable/ic_launcher_{background,foreground,monochrome}.xml.
Android app minimum SDK is 29. Adaptive resources use mipmap-anydpi-v26 for API 26–32 and mipmap-anydpi-v33 for API 33+ with the monochrome layer. Manifest already points to @mipmap/ic_launcher and @mipmap/ic_launcher_round; Gradle already uses vectorDrawables.useSupportLibrary = true. No raster launcher icon is included in app/src/main/res. Do not add the original JPEG to app resources.

Legacy PNGs in legacy-res/ are for a future separate pre-26-compatible project only; copy the density directories into its res if needed. They are not packaged in the current APK. Changing minSdk alone is not a supported way to backport the entire app. play-store-512.png is for store listing, not the APK.

Regenerate from XML: python -m pip install cairosvg Pillow; python tools/export_launcher_art.py. This is an offline developer-only tool, not a runtime/build dependency. It converts the supported subset of Android path/gradient/group attributes to SVG for previews and raster generation. The visual preview is not an Android rendering. No external font is used; the Arabic wordmark is traced path geometry from the supplied reference.

The reference image was redrawn with simplified vector geometry and safe-zone sizing, not converted into a bitmap embedded in XML. The decorative outer edges may be cropped by launcher masks; the critical foreground was rendered and measured on the host within the centered 66dp circle. Native AAPT2/Gradle build and actual launcher mask/themed icon tests remain required.
