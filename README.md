# GeoStamp Camera (PhotonCamera edition)

GeoStamp Camera's geotagging, GPS stamps and signed capture proof, built on top of
[Photon Camera](https://github.com/bjzhou/PhotonCamera) (Apache-2.0). Everything Photon Camera
does is kept as it is; see [README_PHOTON.md](README_PHOTON.md) for its features and [NOTICE](NOTICE)
for what changed.

- Android 11+ (minSdk 30), 64-bit ARM phones.
- Older phones (Android 8–10, or 32-bit): install [GeoStamp Classic](https://github.com/dasavra2002/gps-stamp-camera)
  instead. Photon's camera code needs Android 11 APIs and includes 64-bit-only binary parts, so this
  edition can't run there. The two apps have different app IDs and can be installed side by side.
- Build: `./gradlew :app:assembleDefaultDebug` (CI builds an APK on every push).
