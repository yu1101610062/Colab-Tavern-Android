# Third-party notices

The application source is licensed under the GNU Affero General Public License v3.0. The standard license text is reproduced in LICENSE.

- [Native Shell](https://github.com/longbridge/nsh/tree/v0.9.0) © 2026 Longbridge, Apache-2.0. The build downloads the official CLI and Android embedding distribution. The NSH license is included in the APK assets.
- [Gradle Wrapper](https://github.com/gradle/gradle/tree/v9.4.1) © Gradle, Inc., Apache-2.0. The wrapper downloads a checksum-pinned Gradle distribution.
- [AndroidX](https://developer.android.com/jetpack/androidx), [Kotlin and coroutines](https://github.com/Kotlin/kotlinx.coroutines), [OkHttp](https://github.com/square/okhttp), and [SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml) are obtained through Gradle. See the corresponding projects for their Apache-2.0 notices and transitive dependencies.
- Google Play services is a separately provided Google dependency subject to the [Google APIs terms](https://developers.google.com/terms) and relevant SDK terms. Google Cloud and Colab are third-party services. This project is independently developed.
- The runtime downloads [llama.cpp](https://github.com/ggml-org/llama.cpp/releases/tag/b13171) and may obtain its CUDA runtime bundle. See the upstream MIT license and relevant NVIDIA terms. Neither engine binaries nor model weights are included here.
- The weight sources and pinned revisions are enumerated in [runtime/catalog.json](runtime/catalog.json). Consult each upstream model card and the original model terms before use.
- [SillyTavern](https://github.com/SillyTavern/SillyTavern) and [Character Card V3](https://github.com/kwaroran/character-card-spec-v3) are interoperability references. No third-party chat application, user library, artwork or account data is bundled.
